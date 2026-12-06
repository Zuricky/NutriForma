package com.nutriforma.app.ui.dieta

import androidx.lifecycle.SavedStateHandle
import com.nutriforma.app.data.AppFixture
import com.nutriforma.app.data.MutableClock
import com.nutriforma.app.data.backup.BackupFile
import com.nutriforma.app.data.backup.BackupService
import com.nutriforma.app.domain.nutrition.NutritionCalculator
import com.nutriforma.app.domain.rules.DietRuleEngine
import com.nutriforma.app.domain.rules.WeeklyComplianceCalculator
import com.nutriforma.app.ui.MainDispatcherRule
import com.nutriforma.app.ui.WeekTab
import com.nutriforma.app.ui.awaitUntil
import com.nutriforma.app.ui.awaitValue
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

class DietaViewModelTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @get:Rule
    val mainRule = MainDispatcherRule()

    // Martedì 17 novembre 2026, 08:00 (UTC): la settimana inizia lunedì 16.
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

    private fun newViewModel() = DietaViewModel(
        planRepository = f.planRepository,
        foodRepository = f.foodRepository,
        userProfileRepository = f.profileRepository,
        completionRepository = f.completionRepository,
        complianceCalculator = WeeklyComplianceCalculator(DietRuleEngine(), NutritionCalculator()),
        nutritionCalculator = NutritionCalculator(),
        clock = clock,
        savedStateHandle = SavedStateHandle(),
    )

    private suspend fun DietaViewModel.ready(predicate: (DietaContent) -> Boolean = { true }): DietaContent =
        (uiState.awaitValue { it is DietaUiState.Ready && predicate(it.content) } as DietaUiState.Ready).content

    @Test
    fun createsTheCurrentWeekWhenItIsMissing() = runBlocking {
        f.seedFoods()
        assertTrue(f.planDao.getAll().isEmpty())

        val vm = newViewModel()
        val content = vm.ready()

        assertEquals(monday.toEpochDay(), f.planDao.getAll().single().weekStartEpochDay)
        assertEquals(f.planDao.getAll().single().id, content.planId)
        assertEquals("oggi è martedì", 1, content.selectedDay)
        assertEquals(1, content.days.single { it.isToday }.dayIndex)
    }

    @Test
    fun waitsForTheFoodCatalogueThenRecovers() = runBlocking {
        val vm = newViewModel()
        assertTrue(vm.uiState.awaitValue { true } is DietaUiState.Loading)
        assertTrue(f.planDao.getAll().isEmpty())

        f.seedFoods()

        vm.ready()
        assertEquals(1, f.planDao.getAll().size)
    }

    @Test
    fun recoversWhenThePlanDisappearsAfterStartup() = runBlocking {
        f.seedFoods()
        val vm = newViewModel()
        val first = vm.ready()

        // Il piano sparisce (es. ripristino di un backup senza la settimana corrente).
        f.planDao.deleteAll()
        f.mealDao.deleteForPlan(first.planId)

        val recovered = vm.ready { it.planId != first.planId }
        assertNotEquals(first.planId, recovered.planId)
        assertEquals(35, f.mealDao.meals.value.size)
    }

    @Test
    fun restoringABackupWithoutTheCurrentWeekDoesNotLeaveDietaLoading() = runBlocking {
        f.seedFoods()
        val vm = newViewModel()
        val before = vm.ready()

        // Backup contenente solo una settimana passata.
        val old = f.planRepository.getOrCreateWeek(monday.minusWeeks(3))
        val service = BackupService(
            f.planDao, f.mealDao, f.measurementDao, f.waterDao, f.checkDao, f.transactions, f.profileRepository,
            f.completionRepository, f.extrasRepository, clock, "1.0.1",
        )
        val file: BackupFile = service.buildBackup().let { b -> b.copy(weeklyPlans = b.weeklyPlans.filter { it.id == old.id }) }
        assertTrue(file.weeklyPlans.none { it.weekStartEpochDay == monday.toEpochDay() })

        service.restore(file) // nessun hook: ci pensa il ViewModel

        val recovered = vm.ready { it.planId != before.planId }
        assertNotNull(f.planDao.getByWeekStart(monday.toEpochDay()))
        assertEquals(f.planDao.getByWeekStart(monday.toEpochDay())!!.id, recovered.planId)
    }

    @Test
    fun newWeekAfterMidnightIsLoadedOnRefresh() = runBlocking {
        f.seedFoods()
        val vm = newViewModel()
        val thisWeek = vm.ready()

        // Domenica sera → lunedì mattina: senza refresh la schermata resta sulla settimana vecchia.
        clock.current = Instant.parse("2026-11-23T00:30:00Z")
        assertEquals(thisWeek.planId, vm.ready().planId)

        vm.refreshToday()

        val next = vm.ready { it.planId != thisWeek.planId }
        assertEquals(nextMonday.toEpochDay(), f.planDao.getAll().single { it.id == next.planId }.weekStartEpochDay)
        assertEquals("il giorno selezionato torna a oggi (lunedì)", 0, next.selectedDay)
        assertEquals(0, next.days.single { it.isToday }.dayIndex)
        assertEquals("la settimana vecchia resta nel database", 2, f.planDao.getAll().size)
    }

    @Test
    fun dayChangeInsideTheSameWeekMovesTodayWithoutANewPlan() = runBlocking {
        f.seedFoods()
        val vm = newViewModel()
        val tuesday = vm.ready()
        assertEquals(1, tuesday.days.single { it.isToday }.dayIndex)

        clock.current = Instant.parse("2026-11-18T00:05:00Z")
        vm.refreshToday()

        val wednesday = vm.ready { c -> c.days.single { it.isToday }.dayIndex == 2 }
        assertEquals(tuesday.planId, wednesday.planId)
        assertEquals(2, wednesday.selectedDay)
        assertEquals(1, f.planDao.getAll().size)
    }

    @Test
    fun refreshWithoutDayChangeKeepsTheSelectedDay() = runBlocking {
        f.seedFoods()
        val vm = newViewModel()
        vm.ready()
        vm.selectDay(5)
        assertEquals(5, vm.ready { it.selectedDay == 5 }.selectedDay)

        vm.refreshToday()

        assertEquals(5, vm.ready().selectedDay)
    }

    @Test
    fun retryIsIdempotentWhenTheWeekAlreadyExists() = runBlocking {
        f.seedFoods()
        val vm = newViewModel()
        val first = vm.ready()

        vm.ensurePlan()

        assertEquals(first.planId, vm.ready().planId)
        awaitUntil { f.planDao.getAll().size == 1 }
        assertEquals(35, f.mealDao.meals.value.size)
    }

    @Test
    fun completionTicksAreKeptPerMealAndTriggerTheBackupHook() = runBlocking {
        f.seedFoods()
        val vm = newViewModel()
        val content = vm.ready()
        val meal = content.meals.first()
        val before = f.changes

        vm.setCompleted(meal.mealId, true)

        assertTrue(vm.ready { c -> c.meals.first { it.mealId == meal.mealId }.isCompleted }.meals.first { it.mealId == meal.mealId }.isCompleted)
        awaitUntil { f.changes > before }
    }

    // ---- Questa settimana / prossima settimana -------------------------------------------------------------

    private suspend fun DietaViewModel.nextWeekReady(predicate: (DietaContent) -> Boolean = { true }) =
        ready { it.isNextWeek && predicate(it) }

    private suspend fun DietaViewModel.openGeneratedNextWeek(): DietaContent {
        ready()
        selectWeek(WeekTab.NEXT)
        uiState.awaitValue { it is DietaUiState.NextWeekMissing }
        generateNextWeek()
        return nextWeekReady()
    }

    @Test
    fun weekSelectorShowsItalianDateRanges() = runBlocking {
        f.seedFoods()
        val vm = newViewModel()
        vm.ready()

        val selector = vm.weekSelector.awaitValue { true }
        assertEquals(WeekTab.CURRENT, selector.selected)
        assertEquals("16 – 22 nov", selector.currentRange)
        assertEquals("23 – 29 nov", selector.nextRange)

        vm.selectWeek(WeekTab.NEXT)
        assertEquals("23 – 29 nov", vm.weekSelector.awaitValue { it.selected == WeekTab.NEXT }.selectedRange)
    }

    @Test
    fun nextWeekIsOnlyGeneratedByTheExplicitButtonAndOpensOnMonday() = runBlocking {
        f.seedFoods()
        val vm = newViewModel()
        vm.ready()

        vm.selectWeek(WeekTab.NEXT)

        val empty = vm.uiState.awaitValue { it is DietaUiState.NextWeekMissing } as DietaUiState.NextWeekMissing
        assertEquals(nextMonday, empty.weekStart)
        assertEquals("23 – 29 nov", empty.rangeText)
        assertNull("aprire la scheda non genera nulla", f.planRepository.findWeek(nextMonday))
        assertEquals(1, f.planDao.getAll().size)

        vm.generateNextWeek()

        val next = vm.nextWeekReady()
        val stored = f.planDao.getByWeekStart(nextMonday.toEpochDay())
        assertNotNull(stored)
        assertEquals(stored!!.id, next.planId)
        assertEquals("si parte da lunedì", 0, next.selectedDay)
        assertEquals(7, next.days.size)
        assertTrue("nessun giorno della prossima settimana è oggi", next.days.none { it.isToday })
        assertEquals(listOf(23, 24, 25, 26, 27, 28, 29), next.days.map { it.dayOfMonth })
        assertEquals(11, next.pills.size)
        assertTrue(next.meals.isNotEmpty())
        assertEquals(2, f.planDao.getAll().size)
    }

    @Test
    fun switchingBackToThisWeekSelectsTodayAgain() = runBlocking {
        f.seedFoods()
        val vm = newViewModel()
        val current = vm.ready()
        vm.openGeneratedNextWeek()
        vm.selectDay(4)
        vm.nextWeekReady { it.selectedDay == 4 }

        vm.selectWeek(WeekTab.CURRENT)

        val back = vm.ready { !it.isNextWeek }
        assertEquals(current.planId, back.planId)
        assertEquals("oggi è martedì", 1, back.selectedDay)
        assertEquals(1, back.days.single { it.isToday }.dayIndex)
    }

    @Test
    fun completionIsOnlyOfferedUpToToday() = runBlocking {
        f.seedFoods()
        val vm = newViewModel()
        vm.ready()

        vm.selectDay(0)
        assertTrue("lunedì (passato)", vm.ready { it.selectedDay == 0 }.meals.filterNot { it.isMerged }.all { it.canComplete })
        vm.selectDay(1)
        assertTrue("martedì (oggi)", vm.ready { it.selectedDay == 1 }.meals.all { it.canComplete })
        vm.selectDay(3)
        val thursday = vm.ready { it.selectedDay == 3 }
        assertTrue("giovedì (futuro): niente spunta", thursday.meals.none { it.canComplete })
        assertTrue("ma si può ancora cambiare il pasto", thursday.meals.any { it.canSwap })
    }

    @Test
    fun completingAFutureMealIsANoOp() = runBlocking {
        f.seedFoods()
        val vm = newViewModel()
        val plan = f.planRepository.getOrCreateWeek(monday)
        vm.ready()
        val future = plan.meals.first { it.dayIndex == 5 }
        val todayMeal = plan.meals.first { it.dayIndex == 1 }

        vm.setCompleted(future.id, true)
        vm.setCompleted(todayMeal.id, true)

        awaitUntil { todayMeal.id in f.completionRepository.current() }
        assertFalse(future.id in f.completionRepository.current())
    }

    @Test
    fun nextWeekMealsCannotBeCompletedButCanBeEdited() = runBlocking {
        f.seedFoods()
        val vm = newViewModel()
        val current = f.planRepository.getOrCreateWeek(monday)
        val next = vm.openGeneratedNextWeek()
        assertTrue(next.meals.none { it.canComplete })

        val nextMeal = next.meals.first { it.canSwap }
        vm.setCompleted(nextMeal.mealId, true)
        val todayMeal = current.meals.first { it.dayIndex == 1 }
        vm.setCompleted(todayMeal.id, true)
        awaitUntil { todayMeal.id in f.completionRepository.current() }
        assertFalse(nextMeal.mealId in f.completionRepository.current())

        // Turno lungo e pasto libero agiscono sul piano della prossima settimana, non su quello corrente.
        vm.selectDay(2)
        vm.nextWeekReady { it.selectedDay == 2 }
        vm.setTurnoLungo(2, true)
        assertTrue(vm.nextWeekReady { it.isTurnoLungo }.isTurnoLungo)
        assertTrue(f.planRepository.findWeek(monday)!!.turnoLungoDays.isEmpty())
        val libero = f.planRepository.findWeek(nextMonday)!!.meals.first { it.type == com.nutriforma.app.domain.model.MealType.PRANZO_LIBERO }
        vm.selectDay(libero.dayIndex)
        assertTrue(vm.nextWeekReady { it.selectedDay == libero.dayIndex }.isPranzoLibero)
        vm.setPranzoLibero(libero.id, false)
        assertFalse(vm.nextWeekReady { it.selectedDay == libero.dayIndex && !it.isPranzoLibero }.isPranzoLibero)

        // Cambio pasto sulla prossima settimana.
        val meal = vm.nextWeekReady { c -> c.meals.any { it.canSwap && !it.isFree } }.meals.first { it.canSwap && !it.isFree }
        vm.openSwap(meal.mealId, meal.title)
        val sheet = vm.overlayState.awaitValue { it.swap is SwapSheetState.Loaded }.swap as SwapSheetState.Loaded
        val option = sheet.options.first { it.allowed }
        vm.applySwap(option.index)
        awaitUntil { f.mealDao.getById(meal.mealId)!!.isUserModified }
        assertEquals(nextMonday.toEpochDay(), f.planDao.getById(f.mealDao.getById(meal.mealId)!!.planId)!!.weekStartEpochDay)
    }

    @Test
    fun complimentsAreNeverShownOnTheNextWeek() = runBlocking {
        f.seedFoods()
        val vm = newViewModel()
        val current = f.planRepository.getOrCreateWeek(monday)
        vm.ready()
        current.meals.filter { it.dayIndex == 1 }.forEach { f.completionRepository.setCompleted(it.id, true) }
        assertNotNull(vm.ready { it.motivation != null }.motivation)

        val next = vm.openGeneratedNextWeek()

        assertNull(next.motivation)
        assertNull(vm.nextWeekReady().motivation)
    }

    @Test
    fun mondayRolloverPromotesTheNextWeekAndResetsTheTab() = runBlocking {
        f.seedFoods()
        val vm = newViewModel()
        val next = vm.openGeneratedNextWeek()
        vm.setTurnoLungo(0, true)
        vm.nextWeekReady { it.isTurnoLungo }
        vm.selectDay(3)
        vm.nextWeekReady { it.selectedDay == 3 }

        clock.current = Instant.parse("2026-11-23T00:30:00Z")
        vm.refreshToday()

        assertEquals(WeekTab.CURRENT, vm.weekSelector.awaitValue { it.selected == WeekTab.CURRENT }.selected)
        val promoted = vm.ready { !it.isNextWeek && it.planId == next.planId }
        assertEquals("oggi è lunedì", 0, promoted.selectedDay)
        assertEquals(0, promoted.days.single { it.isToday }.dayIndex)
        assertTrue("le modifiche fatte in anticipo restano", promoted.isTurnoLungo)
        assertTrue("i pasti di oggi ora si possono spuntare", promoted.meals.filterNot { it.isMerged }.all { it.canComplete })
        assertEquals("nessuna settimana nuova creata", 2, f.planDao.getAll().size)
        assertEquals("30 nov – 6 dic", vm.weekSelector.awaitValue { true }.nextRange)
    }
}
