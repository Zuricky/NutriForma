package com.nutriforma.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.nutriforma.app.R
import com.nutriforma.app.domain.model.weekStart
import java.time.LocalDate

/** Le due settimane consultabili (Dieta, Spesa): quella in corso e la successiva. */
enum class WeekTab { CURRENT, NEXT }

/** Selettore "Questa settimana" / "Prossima settimana" con gli intervalli di date (es. "30 nov – 6 dic"). */
data class WeekSelectorUi(val selected: WeekTab, val currentRange: String, val nextRange: String) {
    val selectedRange: String get() = if (selected == WeekTab.CURRENT) currentRange else nextRange
}

private val MONTHS_SHORT = listOf("gen", "feb", "mar", "apr", "mag", "giu", "lug", "ago", "set", "ott", "nov", "dic")

/** "7 – 13 dic" nello stesso mese, "30 nov – 6 dic" a cavallo di due mesi (lunedì – domenica della settimana di [day]). */
fun formatWeekRange(day: LocalDate): String {
    val start = day.weekStart()
    val end = start.plusDays(6)
    val endText = "${end.dayOfMonth} ${MONTHS_SHORT[end.monthValue - 1]}"
    return if (start.month == end.month) {
        "${start.dayOfMonth} – $endText"
    } else {
        "${start.dayOfMonth} ${MONTHS_SHORT[start.monthValue - 1]} – $endText"
    }
}

/** Lunedì della settimana mostrata per [tab], rispetto a [today]. */
fun shownWeekStart(tab: WeekTab, today: LocalDate): LocalDate =
    if (tab == WeekTab.NEXT) today.weekStart().plusWeeks(1) else today.weekStart()

fun buildWeekSelector(today: LocalDate, selected: WeekTab): WeekSelectorUi = WeekSelectorUi(
    selected = selected,
    currentRange = formatWeekRange(today),
    nextRange = formatWeekRange(today.weekStart().plusWeeks(1)),
)

/** Segmented button "Questa settimana" / "Prossima settimana", con l'intervallo di date sotto ciascuna etichetta. */
@Composable
fun WeekSelector(
    selector: WeekSelectorUi,
    enabled: Boolean,
    onSelect: (WeekTab) -> Unit,
    modifier: Modifier = Modifier,
) {
    val description = stringResource(R.string.week_selector_description)
    val tabs = listOf(
        Triple(WeekTab.CURRENT, stringResource(R.string.week_current), selector.currentRange),
        Triple(WeekTab.NEXT, stringResource(R.string.week_next), selector.nextRange),
    )
    SingleChoiceSegmentedButtonRow(modifier.fillMaxWidth().semantics { contentDescription = description }) {
        tabs.forEachIndexed { index, (tab, label, range) ->
            SegmentedButton(
                selected = selector.selected == tab,
                onClick = { onSelect(tab) },
                enabled = enabled,
                shape = SegmentedButtonDefaults.itemShape(index = index, count = tabs.size),
                colors = SegmentedButtonDefaults.colors(
                    activeContainerColor = MaterialTheme.colorScheme.primaryContainer,
                    activeContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    activeBorderColor = MaterialTheme.colorScheme.primary,
                    inactiveContainerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
                    inactiveContentColor = MaterialTheme.colorScheme.onSurface,
                    inactiveBorderColor = MaterialTheme.colorScheme.outlineVariant,
                ),
                icon = {},
                modifier = Modifier.heightIn(min = 56.dp),
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(label, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                    Text(range, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

/** Stato vuoto della prossima settimana non ancora generata, con il pulsante "Genera prossima settimana". */
@Composable
fun NextWeekEmptyState(body: String, isBusy: Boolean, onGenerate: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Surface(shape = CircleShape, color = MaterialTheme.colorScheme.tertiaryContainer) {
            Icon(
                Icons.Outlined.CalendarMonth,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onTertiaryContainer,
                modifier = Modifier.padding(16.dp).size(32.dp),
            )
        }
        Text(
            stringResource(R.string.next_week_empty_title),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 16.dp),
        )
        Text(
            body,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 8.dp),
        )
        Button(
            onClick = onGenerate,
            enabled = !isBusy,
            modifier = Modifier.padding(top = 20.dp).heightIn(min = 48.dp),
        ) {
            Icon(Icons.Outlined.AutoAwesome, contentDescription = null, modifier = Modifier.size(18.dp))
            Text(stringResource(R.string.next_week_generate), modifier = Modifier.padding(start = 6.dp))
        }
    }
}
