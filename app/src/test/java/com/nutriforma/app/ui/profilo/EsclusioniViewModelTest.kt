package com.nutriforma.app.ui.profilo

import com.nutriforma.app.data.AppFixture
import com.nutriforma.app.data.MutableClock
import com.nutriforma.app.domain.TestFoods
import com.nutriforma.app.domain.model.WeekPlan
import com.nutriforma.app.ui.MainDispatcherRule
import com.nutriforma.app.ui.awaitUntil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.Instant
import java.time.LocalDate

class EsclusioniViewModelTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @get:Rule
    val mainRule = MainDispatcherRule()

    // Martedì 17 novembre 2026.
    private val clock = MutableClock(Instant.parse("2026-11-17T08:00:00Z"))
    private val monday = LocalDate.of(2026, 11, 16)
    private val nextMonday = LocalDate.of(2026, 11, 23)
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private lateinit var f: AppFixture
    private lateinit var vm: EsclusioniViewModel

    @Before
    fun setUp() = runBlocking {
        f = AppFixture(tmp.root, clock)
        f.seedFoods()
        vm = EsclusioniViewModel(f.profileRepository, f.foodRepository, f.planRepository, appScope, clock)
    }

    @After
    fun tearDown() {
        appScope.cancel()
        f.close()
    }

    private fun WeekPlan.foodsOfDay(day: Int): Set<String> =
        meals.filter { it.dayIndex == day }.flatMap { m -> m.components.map { it.foodId } }.toSet()

    private fun WeekPlan.containsFrom(food: String, fromDay: Int) = (fromDay..6).any { food in foodsOfDay(it) }

    @Test
    fun exclusionIsAppliedToThisWeekFromTodayAndToTheWholeNextWeek() = runBlocking {
        val current = f.planRepository.getOrCreateWeek(monday)
        val next = f.planRepository.getOrCreateWeek(nextMonday)
        val excludable = TestFoods.all.filter { it.isExcludable }.map { it.id }.toSet()
        val food = (current.foodsOfDay(0) intersect next.foodsOfDay(0) intersect excludable).first()

        vm.toggle(food)

        awaitUntil {
            food in f.profileRepository.current().dislikedFoodIds &&
                !f.planRepository.findWeek(nextMonday)!!.containsFrom(food, 0) &&
                !f.planRepository.findWeek(monday)!!.containsFrom(food, 1)
        }
        val currentAfter = f.planRepository.findWeek(monday)!!
        assertTrue("lunedì è già passato e resta com'era", food in currentAfter.foodsOfDay(0))
        assertEquals(2, f.planDao.getAll().size)
    }

    @Test
    fun exclusionDoesNotGenerateAMissingNextWeek() = runBlocking {
        val current = f.planRepository.getOrCreateWeek(monday)
        val food = current.foodsOfDay(4).first { id -> TestFoods.all.first { it.id == id }.isExcludable }

        vm.toggle(food)

        awaitUntil { !f.planRepository.findWeek(monday)!!.containsFrom(food, 1) }
        assertNull(f.planRepository.findWeek(nextMonday))
    }
}
