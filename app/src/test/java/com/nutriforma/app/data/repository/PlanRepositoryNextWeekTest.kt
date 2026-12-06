package com.nutriforma.app.data.repository

import com.nutriforma.app.data.AppFixture
import com.nutriforma.app.data.MutableClock
import com.nutriforma.app.domain.TestFoods
import com.nutriforma.app.domain.model.WeekPlan
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.Instant
import java.time.LocalDate

/** Settimana corrente + prossima: lettura senza creazione, rigenerazione ed esclusioni su entrambe. */
class PlanRepositoryNextWeekTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // Martedì 17 novembre 2026: settimana corrente dal 16, prossima dal 23.
    private val clock = MutableClock(Instant.parse("2026-11-17T08:00:00Z"))
    private val today = LocalDate.of(2026, 11, 17)
    private val monday = LocalDate.of(2026, 11, 16)
    private val nextMonday = LocalDate.of(2026, 11, 23)
    private lateinit var f: AppFixture

    @Before
    fun setUp() = runBlocking {
        f = AppFixture(tmp.root, clock)
        f.seedFoods()
    }

    @After
    fun tearDown() = f.close()

    private fun WeekPlan.foodsOfDay(day: Int): Set<String> =
        meals.filter { it.dayIndex == day }.flatMap { m -> m.components.map { it.foodId } }.toSet()

    private fun WeekPlan.sequence(): List<List<String>> = meals.map { m -> m.components.map { it.foodId } }

    @Test
    fun findWeekNeverCreatesAPlan() = runBlocking {
        f.planRepository.getOrCreateWeek(today)

        assertNull(f.planRepository.findWeek(nextMonday))
        assertNull(f.planRepository.observeWeek(nextMonday).first())
        assertEquals(1, f.planDao.getAll().size)
        assertEquals(monday, f.planRepository.findWeek(today)!!.weekStart)
    }

    @Test
    fun nextWeekIsCreatedOnRequestAndObserved() = runBlocking {
        val current = f.planRepository.getOrCreateWeek(today)

        val next = f.planRepository.getOrCreateWeek(nextMonday)

        assertNotEquals(current.id, next.id)
        assertEquals(nextMonday, next.weekStart)
        assertEquals(nextMonday.toEpochDay(), next.seed)
        assertEquals(35, next.meals.size)
        assertEquals(next, f.planRepository.observeWeek(nextMonday).first())
        assertEquals("idempotente", next.id, f.planRepository.getOrCreateWeek(nextMonday.plusDays(3)).id)
    }

    @Test
    fun mealDateIsMondayOfItsPlanPlusTheDayIndex() = runBlocking {
        val next = f.planRepository.getOrCreateWeek(nextMonday)
        val friday = next.meals.first { it.dayIndex == 4 }

        assertEquals(LocalDate.of(2026, 11, 27), f.planRepository.mealDate(friday.id))
        assertNull(f.planRepository.mealDate(-1))
    }

    @Test
    fun regeneratingOnlyTouchesTheNextWeekWhenItExists() = runBlocking {
        f.planRepository.getOrCreateWeek(today)

        assertEquals(1, f.planRepository.regenerateUpcomingWeeks(today, seed = 1234L))

        assertNull("la prossima settimana non viene creata", f.planRepository.findWeek(nextMonday))
        assertEquals(1234L, f.planRepository.findWeek(today)!!.seed)
    }

    @Test
    fun regeneratingBothWeeksUsesDistinctSeeds() = runBlocking {
        f.planRepository.getOrCreateWeek(today)
        f.planRepository.getOrCreateWeek(nextMonday)
        f.profileRepository.update { it.copy(cheatMealsPerWeek = 2) }

        assertEquals(2, f.planRepository.regenerateUpcomingWeeks(today, seed = 1234L))

        val current = f.planRepository.findWeek(today)!!
        val next = f.planRepository.findWeek(nextMonday)!!
        assertEquals(1234L, current.seed)
        assertEquals(PlanRepository.nextWeekSeed(1234L), next.seed)
        assertNotEquals(current.seed, next.seed)
        assertNotEquals("le due settimane non ripetono gli stessi pasti", current.sequence(), next.sequence())
        assertEquals(2, current.cheatMealsPerWeek)
        assertEquals(2, next.cheatMealsPerWeek)
        assertEquals(2, f.planDao.getAll().size)
    }

    @Test
    fun exclusionsReachTheWholeNextWeekButNotThePastDaysOfThisWeek() = runBlocking {
        val current = f.planRepository.getOrCreateWeek(today)
        val next = f.planRepository.getOrCreateWeek(nextMonday)
        val excludable = TestFoods.all.filter { it.isExcludable }.map { it.id }.toSet()
        // Un alimento presente lunedì in entrambe le settimane: lunedì di questa settimana è già passato (oggi è martedì).
        val food = (current.foodsOfDay(0) intersect next.foodsOfDay(0) intersect excludable).first()
        f.profileRepository.update { it.copy(dislikedFoodIds = setOf(food)) }

        val warnings = f.planRepository.applyExclusionsToUpcomingWeeks(today)

        val currentAfter = f.planRepository.findWeek(today)!!
        val nextAfter = f.planRepository.findWeek(nextMonday)!!
        assertTrue("i giorni passati restano com'erano", food in currentAfter.foodsOfDay(0))
        assertTrue((1..6).none { food in currentAfter.foodsOfDay(it) })
        assertTrue("prossima settimana ripulita da lunedì", (0..6).none { food in nextAfter.foodsOfDay(it) })
        assertEquals(warnings.size, warnings.distinctBy { it.messageIt }.size)
    }

    @Test
    fun exclusionsDoNotCreateTheNextWeek() = runBlocking {
        val current = f.planRepository.getOrCreateWeek(today)
        val food = current.foodsOfDay(3).first { id -> TestFoods.all.first { it.id == id }.isExcludable }
        f.profileRepository.update { it.copy(dislikedFoodIds = setOf(food)) }

        f.planRepository.applyExclusionsToUpcomingWeeks(today)

        assertNull(f.planRepository.findWeek(nextMonday))
        assertFalse(food in f.planRepository.findWeek(today)!!.foodsOfDay(3))
        assertNotNull(f.planRepository.findWeek(today))
    }
}
