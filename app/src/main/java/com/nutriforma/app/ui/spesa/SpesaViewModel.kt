package com.nutriforma.app.ui.spesa

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nutriforma.app.data.repository.FoodRepository
import com.nutriforma.app.data.repository.PlanRepository
import com.nutriforma.app.data.repository.ShoppingExtrasRepository
import com.nutriforma.app.data.repository.ShoppingRepository
import com.nutriforma.app.domain.model.WeekPlan
import com.nutriforma.app.domain.model.dayIndex
import com.nutriforma.app.domain.model.weekStart
import com.nutriforma.app.domain.shopping.ShoppingListGenerator
import com.nutriforma.app.ui.TodayState
import com.nutriforma.app.ui.WeekSelectorUi
import com.nutriforma.app.ui.WeekTab
import com.nutriforma.app.ui.buildWeekSelector
import com.nutriforma.app.ui.formatWeekRange
import com.nutriforma.app.ui.keepCurrentWeekPresent
import com.nutriforma.app.ui.shownWeekStart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Clock
import java.time.LocalDate

private data class SpesaLocal(
    val wholeWeek: Boolean,
    val selectedDays: Set<Int>,
    val confirmClear: Boolean = false,
    val bootstrapError: String? = null,
    val generatingNextWeek: Boolean = false,
)

/** Settimana mostrata in Spesa, con il suo piano (`null` se non esiste ancora) e le spunte di quel piano. */
private data class ShownWeek(val tab: WeekTab, val weekStart: LocalDate, val plan: WeekPlan?, val checked: Set<String>)

@OptIn(ExperimentalCoroutinesApi::class)
class SpesaViewModel(
    private val planRepository: PlanRepository,
    private val foodRepository: FoodRepository,
    private val shoppingRepository: ShoppingRepository,
    private val extrasRepository: ShoppingExtrasRepository,
    private val generator: ShoppingListGenerator,
    private val clock: Clock,
) : ViewModel() {

    private val todayState = TodayState(clock)
    private val today: StateFlow<LocalDate> = todayState.today
    private val local = MutableStateFlow(SpesaLocal(wholeWeek = true, selectedDays = setOf(today.value.dayIndex())))
    /** Settimana scelta in Spesa: indipendente da quella scelta in Dieta, parte sempre da "Questa settimana". */
    private val selectedWeek = MutableStateFlow(WeekTab.CURRENT)
    /** Piano della settimana mostrata: spunte e "Svuota tutto" agiscono solo su questo. */
    private var currentPlanId: Long? = null

    private val messages = Channel<String>(Channel.BUFFERED)
    /** Messaggi (snackbar) one-off in italiano. */
    val events = messages.receiveAsFlow()

    /** Selettore "Questa settimana" / "Prossima settimana", sempre visibile in cima alla schermata. */
    val weekSelector: StateFlow<WeekSelectorUi> = combine(today, selectedWeek) { day, week -> buildWeekSelector(day, week) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), buildWeekSelector(today.value, WeekTab.CURRENT))

    // La prossima settimana si osserva soltanto: se manca resta vuota finché l'utente non la genera.
    // Piano e spunte viaggiano insieme, così le spunte di una settimana non compaiono mai sull'altra.
    private val shownWeek = combine(today, selectedWeek) { day, week -> week to shownWeekStart(week, day) }
        .flatMapLatest { (week, start) -> planRepository.observeWeek(start).map { plan -> Triple(week, start, plan) } }
        .flatMapLatest { (week, start, plan) ->
            val checks = if (plan == null) flowOf(emptySet()) else shoppingRepository.observeCheckedFoodIds(plan.id)
            checks.map { ShownWeek(week, start, plan, it) }
        }

    val uiState: StateFlow<SpesaUiState> = combine(
        shownWeek, foodRepository.observeFoods(), extrasRepository.extras, local,
    ) { shown, foods, extras, state ->
        val plan = shown.plan
        currentPlanId = plan?.id
        when {
            foods.isNotEmpty() && plan == null && shown.tab == WeekTab.NEXT ->
                SpesaUiState.NextWeekMissing(formatWeekRange(shown.weekStart), state.generatingNextWeek)
            plan == null || foods.isEmpty() ->
                state.bootstrapError?.let { SpesaUiState.Error(it) } ?: SpesaUiState.Loading
            else -> {
                val isNextWeek = shown.tab == WeekTab.NEXT
                val range = shoppingDayRange(shown.tab, state.wholeWeek, state.selectedDays)
                val items = generator.generate(plan.meals, foods.associateBy { it.id }, shown.checked, range)
                // Gli extra manuali non dipendono dai giorni né dalla settimana: restano sempre visibili.
                SpesaUiState.Ready(
                    wholeWeek = isNextWeek || state.wholeWeek,
                    selectedDays = state.selectedDays,
                    content = buildSpesaContent(items, extras),
                    confirmClear = state.confirmClear,
                    isNextWeek = isNextWeek,
                    weekRange = formatWeekRange(plan.weekStart),
                )
            }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SpesaUiState.Loading)

    init {
        // La scheda Spesa può aprirsi prima della Dieta (o dopo un ripristino senza la settimana corrente): la crea se manca.
        viewModelScope.keepCurrentWeekPresent(today, planRepository, foodRepository) { error ->
            local.update {
                it.copy(bootstrapError = if (error == null) null else "Non riesco a preparare la lista della spesa. Riprova.")
            }
        }
    }

    /**
     * Da chiamare quando l'app torna in primo piano o passa la mezzanotte: aggiorna "oggi" e quindi la settimana.
     * Al cambio di settimana si torna su "Questa settimana", che ora è il piano preparato come "prossima" con le sue
     * spunte. La scheda cambia prima della data, così non si vede mai la settimana "dopo la prossima".
     */
    fun refreshToday() {
        val previous = today.value
        val now = LocalDate.now(clock)
        if (now == previous) return
        if (now.weekStart() != previous.weekStart()) selectedWeek.value = WeekTab.CURRENT
        local.update { it.copy(selectedDays = setOf(now.dayIndex())) }
        todayState.refresh()
    }

    // ---- Questa settimana / prossima settimana --------------------------------------------------------------

    fun selectWeek(week: WeekTab) {
        selectedWeek.value = week
    }

    /** Genera la prossima settimana su richiesta esplicita (pulsante "Genera prossima settimana"). Idempotente. */
    fun generateNextWeek() {
        if (local.value.generatingNextWeek) return
        local.update { it.copy(generatingNextWeek = true) }
        viewModelScope.launch {
            try {
                foodRepository.observeFoods().first { it.isNotEmpty() }
                planRepository.getOrCreateWeek(shownWeekStart(WeekTab.NEXT, today.value))
                messages.trySend("Prossima settimana pronta")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                messages.trySend("Non riesco a generare la prossima settimana. Riprova.")
            } finally {
                local.update { it.copy(generatingNextWeek = false) }
            }
        }
    }

    /** Riprova a creare la settimana corrente dopo un errore (idempotente). */
    fun ensurePlan() {
        local.update { it.copy(bootstrapError = null) }
        viewModelScope.launch {
            try {
                foodRepository.observeFoods().first { it.isNotEmpty() }
                planRepository.getOrCreateWeek(today.value)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                local.update { it.copy(bootstrapError = "Non riesco a preparare la lista della spesa. Riprova.") }
            }
        }
    }

    // ---- Filtro giorni -------------------------------------------------------------------------------------

    fun setWholeWeek(wholeWeek: Boolean) = local.update { it.copy(wholeWeek = wholeWeek) }

    fun toggleDay(dayIndex: Int) = local.update {
        val days = if (dayIndex in it.selectedDays) it.selectedDays - dayIndex else it.selectedDays + dayIndex
        it.copy(selectedDays = days)
    }

    // ---- Spunte / extra ------------------------------------------------------------------------------------

    fun setChecked(key: String, checked: Boolean) {
        launchSafely("Non riesco ad aggiornare la lista.") {
            when {
                key.startsWith(FOOD_KEY_PREFIX) -> {
                    val planId = currentPlanId ?: return@launchSafely
                    shoppingRepository.setChecked(planId, key.removePrefix(FOOD_KEY_PREFIX), checked)
                }
                key.startsWith(EXTRA_KEY_PREFIX) -> extrasRepository.setChecked(key.removePrefix(EXTRA_KEY_PREFIX), checked)
            }
        }
    }

    fun addExtra(name: String) {
        launchSafely("Non riesco ad aggiungere la voce.") {
            if (!extrasRepository.add(name)) messages.trySend("Scrivi il nome della voce da aggiungere.")
        }
    }

    fun removeExtra(key: String) {
        if (!key.startsWith(EXTRA_KEY_PREFIX)) return
        launchSafely("Non riesco a rimuovere la voce.") { extrasRepository.remove(key.removePrefix(EXTRA_KEY_PREFIX)) }
    }

    // ---- Svuota tutto --------------------------------------------------------------------------------------

    fun requestClear() = local.update { it.copy(confirmClear = true) }

    fun dismissClear() = local.update { it.copy(confirmClear = false) }

    /**
     * Azzera le spunte della settimana mostrata (tutto torna in "Da comprare") e cancella gli extra manuali, che sono
     * comuni alle due settimane. Le spunte dell'altra settimana restano come sono.
     */
    fun confirmClear() {
        local.update { it.copy(confirmClear = false) }
        launchSafely("Non riesco a svuotare la lista.") {
            currentPlanId?.let { shoppingRepository.clearChecks(it) }
            extrasRepository.clear()
            messages.trySend("Lista azzerata")
        }
    }

    private fun launchSafely(errorMessage: String, block: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                messages.trySend(errorMessage)
            }
        }
    }
}
