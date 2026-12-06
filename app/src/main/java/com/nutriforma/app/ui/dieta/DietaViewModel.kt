package com.nutriforma.app.ui.dieta

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nutriforma.app.data.preferences.UserProfileRepository
import com.nutriforma.app.data.repository.FoodRepository
import com.nutriforma.app.data.repository.MealCompletionRepository
import com.nutriforma.app.data.repository.PlanRepository
import com.nutriforma.app.domain.model.TurnoLungoDay
import com.nutriforma.app.domain.model.dayIndex
import com.nutriforma.app.domain.model.weekStart
import com.nutriforma.app.domain.nutrition.NutritionCalculator
import com.nutriforma.app.domain.rules.WeeklyComplianceCalculator
import com.nutriforma.app.domain.swap.MealAlternative
import com.nutriforma.app.ui.TodayState
import com.nutriforma.app.ui.WeekSelectorUi
import com.nutriforma.app.ui.WeekTab
import com.nutriforma.app.ui.buildWeekSelector
import com.nutriforma.app.ui.formatWeekRange
import com.nutriforma.app.ui.shownWeekStart
import com.nutriforma.app.ui.keepCurrentWeekPresent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Clock
import java.time.LocalDate

/** Dialogs / sheets that sit on top of the screen content. */
data class DietaOverlay(
    val confirmRegenerate: Boolean = false,
    val isBusy: Boolean = false,
    val swap: SwapSheetState? = null,
    val bootstrapError: String? = null,
)

class DietaViewModel(
    private val planRepository: PlanRepository,
    private val foodRepository: FoodRepository,
    private val userProfileRepository: UserProfileRepository,
    private val completionRepository: MealCompletionRepository,
    private val complianceCalculator: WeeklyComplianceCalculator,
    private val nutritionCalculator: NutritionCalculator,
    private val clock: Clock,
    private val savedStateHandle: SavedStateHandle,
) : ViewModel() {

    private val todayState = TodayState(clock)
    private val today: StateFlow<LocalDate> = todayState.today
    private val selectedDay = savedStateHandle.getStateFlow(KEY_SELECTED_DAY, today.value.dayIndex())
    private val selectedWeek: StateFlow<WeekTab> = savedStateHandle.getStateFlow(KEY_SELECTED_WEEK, WeekTab.CURRENT.name)
        .map { name -> WeekTab.entries.firstOrNull { it.name == name } ?: WeekTab.CURRENT }
        .stateIn(viewModelScope, SharingStarted.Eagerly, WeekTab.CURRENT)
    private val overlay = MutableStateFlow(DietaOverlay())

    private val messages = Channel<String>(Channel.BUFFERED)
    /** One-off Italian snackbar messages. */
    val events = messages.receiveAsFlow()

    /** Alternatives of the open swap sheet, in the same order as [SwapSheetState.Loaded.options]. */
    private var pendingAlternatives: List<MealAlternative> = emptyList()
    private var pendingMealId: Long? = null
    /** Piano della settimana mostrata (questa o la prossima): le azioni di modifica agiscono su questo. */
    private var currentPlanId: Long? = null

    /** Selettore "Questa settimana" / "Prossima settimana", sempre visibile in cima alla schermata. */
    val weekSelector: StateFlow<WeekSelectorUi> = combine(today, selectedWeek) { day, week -> buildWeekSelector(day, week) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), buildWeekSelector(today.value, WeekTab.CURRENT))

    @OptIn(ExperimentalCoroutinesApi::class)
    private val content: StateFlow<DietaUiState> = combine(today, selectedWeek) { day, week -> day to week }.flatMapLatest { (currentDay, week) ->
        // La prossima settimana si osserva soltanto: se manca resta vuota finché l'utente non la genera.
        val shownWeekStart = shownWeekStart(week, currentDay)
        combine(
            planRepository.observeWeek(shownWeekStart),
            foodRepository.observeFoods(),
            userProfileRepository.profile,
            completionRepository.completedMealIds,
            selectedDay,
        ) { plan, foods, profile, completed, day ->
            if (plan == null || foods.isEmpty()) {
                currentPlanId = null
                if (week == WeekTab.NEXT && foods.isNotEmpty()) {
                    DietaUiState.NextWeekMissing(shownWeekStart, formatWeekRange(shownWeekStart))
                } else {
                    DietaUiState.Loading
                }
            } else {
                currentPlanId = plan.id
                DietaUiState.Ready(
                    buildDietaContent(plan, foods, profile, completed, day, currentDay, complianceCalculator, nutritionCalculator),
                )
            }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), DietaUiState.Loading)

    val uiState: StateFlow<DietaUiState> = combine(content, overlay) { state, o ->
        if (state is DietaUiState.Loading && o.bootstrapError != null) DietaUiState.Error(o.bootstrapError) else state
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), DietaUiState.Loading)

    val overlayState: StateFlow<DietaOverlay> = overlay

    init {
        // Crea la settimana corrente se manca (primo avvio, cambio settimana, ripristino di un backup senza di essa).
        viewModelScope.keepCurrentWeekPresent(today, planRepository, foodRepository) { error ->
            overlay.update {
                it.copy(bootstrapError = if (error == null) null else "Non riesco a preparare la dieta della settimana. Riprova.")
            }
        }
    }

    // ---- Bootstrap / giorno corrente -----------------------------------------------------------------------

    /**
     * Da chiamare quando l'app torna in primo piano o passa la mezzanotte: aggiorna "oggi" e quindi la settimana.
     * Al cambio di settimana si torna su "Questa settimana" (che ora è il piano preparato come "prossima", con tutte
     * le sue modifiche); negli altri giorni la settimana in corso torna a mostrare oggi.
     */
    fun refreshToday() {
        val previous = today.value
        val now = LocalDate.now(clock)
        if (now == previous) return
        // Scheda e giorno si aggiornano prima della data, così non si vede mai la settimana "dopo la prossima".
        if (now.weekStart() != previous.weekStart()) {
            savedStateHandle[KEY_SELECTED_WEEK] = WeekTab.CURRENT.name
            selectDay(now.dayIndex())
        } else if (currentWeekTab() == WeekTab.CURRENT) {
            selectDay(now.dayIndex())
        }
        todayState.refresh()
    }

    // ---- Questa settimana / prossima settimana --------------------------------------------------------------

    /** Cambia settimana mostrata: su "Questa settimana" si parte da oggi, sulla prossima da lunedì. */
    fun selectWeek(week: WeekTab) {
        savedStateHandle[KEY_SELECTED_WEEK] = week.name
        selectDay(defaultDayIndex(week, today.value))
    }

    /** Genera la prossima settimana su richiesta esplicita (pulsante "Genera prossima settimana"). Idempotente. */
    fun generateNextWeek() {
        runAction("Non riesco a generare la prossima settimana. Riprova.") {
            planRepository.getOrCreateWeek(today.value.weekStart().plusWeeks(1))
            if (currentWeekTab() == WeekTab.NEXT) selectDay(0)
            messages.trySend("Prossima settimana pronta")
        }
    }

    private fun currentWeekTab(): WeekTab =
        savedStateHandle.get<String>(KEY_SELECTED_WEEK)?.let { name -> WeekTab.entries.firstOrNull { it.name == name } }
            ?: WeekTab.CURRENT

    /** Riprova a creare la settimana corrente dopo un errore (attende il catalogo alimenti). */
    fun ensurePlan() {
        overlay.update { it.copy(bootstrapError = null) }
        viewModelScope.launch {
            try {
                foodRepository.observeFoods().first { it.isNotEmpty() }
                planRepository.getOrCreateWeek(today.value)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                overlay.update { it.copy(bootstrapError = "Non riesco a preparare la dieta della settimana. Riprova.") }
            }
        }
    }

    // ---- Day / completion ----------------------------------------------------------------------------------

    fun selectDay(dayIndex: Int) {
        savedStateHandle[KEY_SELECTED_DAY] = dayIndex.coerceIn(0, 6)
    }

    /** Spunta "Completato"; nessun effetto sui pasti dei giorni futuri (la spunta lì non è nemmeno mostrata). */
    fun setCompleted(mealId: Long, completed: Boolean) {
        viewModelScope.launch {
            try {
                val date = planRepository.mealDate(mealId) ?: return@launch
                if (date.isAfter(today.value)) return@launch
                completionRepository.setCompleted(mealId, completed)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                messages.trySend("Non riesco a salvare il pasto completato.")
            }
        }
    }

    // ---- Turno lungo / pasto libero ------------------------------------------------------------------------

    fun setTurnoLungo(dayIndex: Int, enabled: Boolean) {
        val planId = currentPlanId ?: return
        runAction("Non riesco a modificare il turno lungo.") {
            val config = if (enabled) {
                val profile = userProfileRepository.current()
                TurnoLungoDay(dayIndex, profile.turnoLungoDefaultOption, profile.turnoLungoDefaultSlot)
            } else {
                null
            }
            planRepository.setTurnoLungo(planId, dayIndex, config)
        }
    }

    fun setPranzoLibero(mealId: Long, enabled: Boolean) {
        runAction("Non riesco a modificare il pasto libero.") { planRepository.setPranzoLibero(mealId, enabled) }
    }

    // ---- Regenerate week -----------------------------------------------------------------------------------

    fun requestRegenerate() = overlay.update { it.copy(confirmRegenerate = true) }

    fun dismissRegenerate() = overlay.update { it.copy(confirmRegenerate = false) }

    fun confirmRegenerate() {
        val planId = currentPlanId ?: return
        overlay.update { it.copy(confirmRegenerate = false) }
        runAction("Non riesco a generare la settimana. Riprova.") {
            planRepository.regenerateWeek(planId, clock.millis())
            messages.trySend("Nuova settimana generata")
        }
    }

    // ---- Swap ----------------------------------------------------------------------------------------------

    fun openSwap(mealId: Long, title: String) {
        pendingMealId = mealId
        pendingAlternatives = emptyList()
        overlay.update { it.copy(swap = SwapSheetState.Loading(title)) }
        viewModelScope.launch {
            try {
                val alternatives = planRepository.swapAlternatives(mealId)
                val foodsById = foodRepository.getFoods().associateBy { it.id }
                if (pendingMealId != mealId) return@launch // sheet closed meanwhile
                pendingAlternatives = alternatives
                overlay.update {
                    it.copy(swap = SwapSheetState.Loaded(title, alternatives.mapIndexed { i, a -> swapOptionUi(i, a, foodsById) }))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                closeSwap()
                messages.trySend("Non riesco a caricare le alternative.")
            }
        }
    }

    fun closeSwap() {
        pendingMealId = null
        pendingAlternatives = emptyList()
        overlay.update { it.copy(swap = null) }
    }

    fun applySwap(optionIndex: Int) {
        val mealId = pendingMealId ?: return
        val alternative = pendingAlternatives.getOrNull(optionIndex) ?: return
        if (!alternative.allowed) return
        closeSwap()
        runAction("Non riesco a cambiare il pasto.") {
            planRepository.applyAlternative(mealId, alternative.components, alternative.type)
            messages.trySend("Pasto cambiato")
        }
    }

    // ---- Helpers -------------------------------------------------------------------------------------------

    private fun runAction(errorMessage: String, block: suspend () -> Unit) {
        viewModelScope.launch {
            overlay.update { it.copy(isBusy = true) }
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalStateException) {
                messages.trySend(e.message ?: errorMessage) // domain guards carry an Italian message
            } catch (e: Exception) {
                messages.trySend(errorMessage)
            } finally {
                overlay.update { it.copy(isBusy = false) }
            }
        }
    }

    private companion object {
        const val KEY_SELECTED_DAY = "selected_day"
        const val KEY_SELECTED_WEEK = "selected_week"
    }
}
