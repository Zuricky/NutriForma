package com.nutriforma.app.ui.spesa

import androidx.lifecycle.SavedStateHandle
import com.nutriforma.app.data.AppFixture
import com.nutriforma.app.data.MutableClock
import com.nutriforma.app.domain.nutrition.NutritionCalculator
import com.nutriforma.app.domain.rules.DietRuleEngine
import com.nutriforma.app.domain.rules.WeeklyComplianceCalculator
import com.nutriforma.app.domain.shopping.DayRange
import com.nutriforma.app.domain.shopping.ShoppingListGenerator
import com.nutriforma.app.ui.MainDispatcherRule
import com.nutriforma.app.ui.WeekTab
import com.nutriforma.app.ui.awaitUntil
import com.nutriforma.app.ui.awaitValue
import com.nutriforma.app.ui.dieta.DietaViewModel
import com.nutriforma.app.ui.nextEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.CopyOnWriteArrayList

class SpesaViewModelTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @get:Rule
    val mainRule = MainDispatcherRule()

    private val clock = MutableClock(Instant.parse("2026-11-17T08:00:00Z"))
    private val monday = LocalDate.of(2026, 11, 16)
    private val nextMonday = LocalDate.of(2026, 11, 23)
    private lateinit var f: AppFixture

    @Before
    fun setUp() {
        f = AppFixture(tmp.root, clock)
    }

    @After
    fun tearDown() = f.close()

    private fun newViewModel() = SpesaViewModel(
        planRepository = f.planRepository,
        foodRepository = f.foodRepository,
        shoppingRepository = f.shoppingRepository,
        extrasRepository = f.extrasRepository,
        generator = ShoppingListGenerator(),
        clock = clock,
    )

    private suspend fun SpesaViewModel.ready(predicate: (SpesaUiState.Ready) -> Boolean = { true }): SpesaUiState.Ready =
        uiState.awaitValue { it is SpesaUiState.Ready && predicate(it) } as SpesaUiState.Ready

    private fun SpesaUiState.Ready.keys(purchased: Boolean = false): List<String> =
        (if (purchased) content.purchased else content.toBuy).flatMap { s -> s.rows.map { it.key } }

    private fun SpesaUiState.Ready.allKeys(): List<String> = keys() + keys(purchased = true)

    private suspend fun checkedFoods(planId: Long): Set<String> =
        f.checkDao.getAll().filter { it.planId == planId && it.isChecked }.map { it.foodId }.toSet()

    @Test
    fun spesaOpenedBeforeDietaCreatesTheWeek() = runBlocking {
        f.seedFoods()
        val vm = newViewModel()

        val state = vm.ready()

        assertEquals(monday.toEpochDay(), f.planDao.getAll().single().weekStartEpochDay)
        assertTrue(state.content.toBuyCount > 0)
        assertEquals(setOf(1), state.selectedDays)
    }

    @Test
    fun recoversWhenThePlanDisappears() = runBlocking {
        f.seedFoods()
        val vm = newViewModel()
        vm.ready()
        val oldId = f.planDao.getAll().single().id

        f.planDao.deleteAll()
        f.mealDao.deleteForPlan(oldId)

        awaitUntil { f.planDao.getByWeekStart(monday.toEpochDay())?.id?.let { it != oldId } == true }
        assertTrue(vm.ready().content.toBuyCount > 0)
    }

    @Test
    fun staysLoadingOnlyUntilTheCatalogueIsSeeded() = runBlocking {
        val vm = newViewModel()
        assertTrue(vm.uiState.awaitValue { true } is SpesaUiState.Loading)

        f.seedFoods()

        assertTrue(vm.ready().content.toBuyCount > 0)
    }

    @Test
    fun newWeekAfterMidnightStartsFromACleanList() = runBlocking {
        f.seedFoods()
        val vm = newViewModel()
        val thisWeek = vm.ready()
        val food = thisWeek.keys().first { it.startsWith(FOOD_KEY_PREFIX) }
        vm.setChecked(food, true)
        vm.ready { food in it.keys(purchased = true) }
        vm.addExtra("Detersivo")
        vm.ready { s -> (s.keys() + s.keys(purchased = true)).any { it.startsWith(EXTRA_KEY_PREFIX) } }

        clock.current = Instant.parse("2026-11-23T00:10:00Z")
        vm.refreshToday()

        val next = vm.ready { food !in it.keys(purchased = true) }
        assertNotNull(f.planDao.getByWeekStart(nextMonday.toEpochDay()))
        assertEquals("settimana nuova = nessuna spunta", emptyList<String>(), next.keys(purchased = true).filter { it.startsWith(FOOD_KEY_PREFIX) })
        assertEquals("il filtro giorni riparte da oggi (lunedì)", setOf(0), next.selectedDays)
        assertTrue("gli extra manuali non dipendono dalla settimana", (next.keys() + next.keys(purchased = true)).any { it.startsWith(EXTRA_KEY_PREFIX) })
    }

    @Test
    fun withoutRefreshTheOldWeekIsKept() = runBlocking {
        f.seedFoods()
        val vm = newViewModel()
        vm.ready()
        clock.current = Instant.parse("2026-11-23T00:10:00Z")
        assertEquals(1, f.planDao.getAll().size)
        assertFalse(f.planDao.getAll().any { it.weekStartEpochDay == nextMonday.toEpochDay() })
        vm.refreshToday()
        awaitUntil { f.planDao.getByWeekStart(nextMonday.toEpochDay()) != null }
    }

    @Test
    fun shoppingMutationsTriggerTheBackupHook() = runBlocking {
        f.seedFoods()
        val vm = newViewModel()
        val state = vm.ready()
        val food = state.keys().first { it.startsWith(FOOD_KEY_PREFIX) }

        val c0 = f.changes
        vm.setChecked(food, true)
        vm.ready { food in it.keys(purchased = true) }
        awaitUntil { f.changes > c0 }

        val c1 = f.changes
        vm.addExtra("Sale")
        awaitUntil { f.extrasRepository.current().isNotEmpty() }
        awaitUntil { f.changes > c1 }

        val extraKey = EXTRA_KEY_PREFIX + f.extrasRepository.current().single().id
        val c2 = f.changes
        vm.setChecked(extraKey, true)
        awaitUntil { f.extrasRepository.current().single().isChecked }
        awaitUntil { f.changes > c2 }
    }

    // ---- Questa settimana / prossima settimana -----------------------------------------------------------------

    @Test
    fun startsOnThisWeekAndIgnoresTheWeekChosenInDieta() = runBlocking {
        f.seedFoods()
        val dieta = DietaViewModel(
            planRepository = f.planRepository,
            foodRepository = f.foodRepository,
            userProfileRepository = f.profileRepository,
            completionRepository = f.completionRepository,
            complianceCalculator = WeeklyComplianceCalculator(DietRuleEngine(), NutritionCalculator()),
            nutritionCalculator = NutritionCalculator(),
            clock = clock,
            savedStateHandle = SavedStateHandle(),
        )
        dieta.selectWeek(WeekTab.NEXT)
        val vm = newViewModel()

        val selector = vm.weekSelector.awaitValue { true }
        assertEquals(WeekTab.CURRENT, selector.selected)
        assertEquals("16 – 22 nov", selector.currentRange)
        assertEquals("23 – 29 nov", selector.nextRange)
        assertFalse(vm.ready().isNextWeek)

        vm.selectWeek(WeekTab.NEXT)
        assertEquals(WeekTab.NEXT, vm.weekSelector.awaitValue { it.selected == WeekTab.NEXT }.selected)
        vm.selectWeek(WeekTab.CURRENT)
        assertEquals("16 – 22 nov", vm.weekSelector.awaitValue { it.selected == WeekTab.CURRENT }.selectedRange)
        assertEquals(WeekTab.NEXT, dieta.weekSelector.awaitValue { it.selected == WeekTab.NEXT }.selected)
    }

    @Test
    fun missingNextWeekShowsTheEmptyStateUntilItIsGeneratedFromSpesa() = runBlocking {
        f.seedFoods()
        val vm = newViewModel()
        vm.ready()

        vm.selectWeek(WeekTab.NEXT)

        val missing = vm.uiState.awaitValue { it is SpesaUiState.NextWeekMissing } as SpesaUiState.NextWeekMissing
        assertEquals("23 – 29 nov", missing.rangeText)
        assertFalse(missing.isGenerating)
        assertEquals("cambiare scheda non genera nulla", listOf(monday.toEpochDay()), f.planDao.getAll().map { it.weekStartEpochDay })

        vm.generateNextWeek()

        assertEquals("Prossima settimana pronta", vm.events.nextEvent())
        val next = vm.ready { it.isNextWeek }
        assertTrue(next.content.toBuyCount > 0)
        assertEquals("23 – 29 nov", next.weekRange)
        assertNotNull(f.planRepository.findWeek(nextMonday))
        assertEquals(2, f.planDao.getAll().size)
    }

    @Test
    fun nextWeekListAlwaysCoversMondayToSundayWhateverTheDayFilter() = runBlocking {
        f.seedFoods()
        val vm = newViewModel()
        vm.ready()
        vm.setWholeWeek(false)
        val todayOnly = vm.ready { !it.wholeWeek }
        assertEquals(setOf(1), todayOnly.selectedDays)
        val nextPlan = f.planRepository.getOrCreateWeek(nextMonday)

        vm.selectWeek(WeekTab.NEXT)

        val next = vm.ready { it.isNextWeek }
        assertTrue("sulla prossima settimana il filtro giorni non vale", next.wholeWeek)
        val foods = f.foodRepository.getFoods().associateBy { it.id }
        val wholeWeek = ShoppingListGenerator().generate(nextPlan.meals, foods, emptySet(), DayRange.WholeWeek)
        assertEquals(wholeWeek.map { FOOD_KEY_PREFIX + it.foodId }.toSet(), next.keys().toSet())

        vm.selectWeek(WeekTab.CURRENT)
        val back = vm.ready { !it.isNextWeek }
        assertFalse("il filtro della settimana in corso resta com'era", back.wholeWeek)
        assertEquals(setOf(1), back.selectedDays)
    }

    @Test
    fun dayRangeIgnoresTheFilterOnNextWeek() {
        assertEquals(DayRange.WholeWeek, shoppingDayRange(WeekTab.NEXT, wholeWeek = false, selectedDays = setOf(3)))
        assertEquals(DayRange.WholeWeek, shoppingDayRange(WeekTab.NEXT, wholeWeek = false, selectedDays = emptySet()))
        assertEquals(DayRange.Days(setOf(3)), shoppingDayRange(WeekTab.CURRENT, wholeWeek = false, selectedDays = setOf(3)))
        assertEquals(DayRange.WholeWeek, shoppingDayRange(WeekTab.CURRENT, wholeWeek = true, selectedDays = setOf(3)))
    }

    @Test
    fun checksBelongToTheShownWeekWhileExtrasAreShared() = runBlocking {
        f.seedFoods()
        val vm = newViewModel()
        val current = vm.ready()
        val currentPlan = f.planRepository.findWeek(monday)!!
        val nextPlan = f.planRepository.getOrCreateWeek(nextMonday)
        val currentFood = current.keys().first { it.startsWith(FOOD_KEY_PREFIX) }
        vm.setChecked(currentFood, true)
        vm.ready { currentFood in it.keys(purchased = true) }
        vm.addExtra("Detersivo")
        vm.ready { s -> s.allKeys().any { it.startsWith(EXTRA_KEY_PREFIX) } }

        vm.selectWeek(WeekTab.NEXT)
        val next = vm.ready { it.isNextWeek }
        assertTrue("l'extra compare anche sulla prossima settimana", next.allKeys().any { it.startsWith(EXTRA_KEY_PREFIX) })
        assertTrue("nessuna spunta della settimana in corso", next.keys(purchased = true).none { it.startsWith(FOOD_KEY_PREFIX) })
        val nextFood = next.keys().first { it.startsWith(FOOD_KEY_PREFIX) }
        vm.setChecked(nextFood, true)
        vm.ready { it.isNextWeek && nextFood in it.keys(purchased = true) }

        assertEquals(setOf(currentFood.removePrefix(FOOD_KEY_PREFIX)), checkedFoods(currentPlan.id))
        assertEquals(setOf(nextFood.removePrefix(FOOD_KEY_PREFIX)), checkedFoods(nextPlan.id))

        // "Svuota tutto" sulla prossima settimana: azzera solo le sue spunte, gli extra (comuni) spariscono ovunque.
        vm.requestClear()
        assertEquals("23 – 29 nov", vm.ready { it.confirmClear }.weekRange)
        vm.confirmClear()
        assertEquals("Lista azzerata", vm.events.nextEvent())
        awaitUntil { checkedFoods(nextPlan.id).isEmpty() && f.extrasRepository.current().isEmpty() }
        assertEquals(setOf(currentFood.removePrefix(FOOD_KEY_PREFIX)), checkedFoods(currentPlan.id))

        vm.selectWeek(WeekTab.CURRENT)
        val back = vm.ready { !it.isNextWeek && it.allKeys().none { k -> k.startsWith(EXTRA_KEY_PREFIX) } }
        assertTrue(currentFood in back.keys(purchased = true))
    }

    @Test
    fun mondayRolloverReturnsToThisWeekWithThePreparedListAndItsChecks() = runBlocking {
        f.seedFoods()
        val vm = newViewModel()
        vm.ready()
        val nextPlan = f.planRepository.getOrCreateWeek(nextMonday)
        vm.selectWeek(WeekTab.NEXT)
        val nextFood = vm.ready { it.isNextWeek }.keys().first { it.startsWith(FOOD_KEY_PREFIX) }
        vm.setChecked(nextFood, true)
        vm.ready { it.isNextWeek && nextFood in it.keys(purchased = true) }

        val seen = CopyOnWriteArrayList<SpesaUiState>()
        val recorder = launch(Dispatchers.Unconfined) { vm.uiState.collect { seen += it } }
        seen.clear()
        clock.current = Instant.parse("2026-11-23T00:10:00Z")
        vm.refreshToday()

        val promoted = vm.ready { !it.isNextWeek && nextFood in it.keys(purchased = true) }
        recorder.cancel()
        assertEquals(WeekTab.CURRENT, vm.weekSelector.awaitValue { it.selected == WeekTab.CURRENT }.selected)
        assertEquals("23 – 29 nov", promoted.weekRange)
        assertEquals(setOf(0), promoted.selectedDays)
        assertTrue("nessuno stato vuoto durante il cambio di settimana", seen.none { it is SpesaUiState.NextWeekMissing })
        assertEquals(nextPlan.id, f.planRepository.findWeek(nextMonday)!!.id)
        assertNull("la settimana dopo non viene creata da sola", f.planRepository.findWeek(nextMonday.plusWeeks(1)))
        assertEquals(2, f.planDao.getAll().size)
    }
}
