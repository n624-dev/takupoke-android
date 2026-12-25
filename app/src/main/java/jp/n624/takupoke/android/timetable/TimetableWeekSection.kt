package jp.n624.takupoke.android.timetable

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import jp.n624.takupoke.android.shell.ButtonRow
import jp.n624.takupoke.android.shell.InlineWarning
import jp.n624.takupoke.android.shell.ListRow
import jp.n624.takupoke.android.shell.LoadingRow
import jp.n624.takupoke.android.shell.NavigationRow
import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.common.monday
import jp.n624.takupoke.core.l10n.tr

/** Shows the first of [candidates] that fits the width; the last one is used in any case. */
@Composable
private fun FirstFitting(modifier: Modifier, candidates: List<@Composable () -> Unit>) {
    SubcomposeLayout(modifier) { constraints ->
        // Trials stay composed, so their buttons must not appear beside the ones shown.
        val fitting = candidates.dropLast(1).indices.firstOrNull { index ->
            val trial = subcompose("trial $index") { Box(Modifier.clearAndSetSemantics { }) { candidates[index]() } }
            trial.maxOf { it.maxIntrinsicWidth(constraints.maxHeight) } <= constraints.maxWidth
        }
        val placeables = subcompose("shown", candidates[fitting ?: candidates.lastIndex])
            .map { it.measure(constraints.copy(minHeight = 0)) }
        layout(constraints.maxWidth, placeables.maxOf { it.height }) {
            placeables.forEach { it.placeRelative((constraints.maxWidth - it.width) / 2, 0) }
        }
    }
}

/** 「前週」, the dates of the week as a calendar button, and 「翌週」. A week without data has no button. */
@Composable
internal fun WeekControls(week: LocalDate, bounds: ClosedRange<LocalDate>, onMove: (Int) -> Unit, onCalendar: () -> Unit) {
    val end = week.plusDays(6)
    val full = JapaneseDateDisplay.weekRange(week, ending = end, compact = false)
    val compact = JapaneseDateDisplay.weekRange(week, ending = end, compact = true)
    val spoken = tr("%@から%@", JapaneseDateDisplay.monthDay(week), JapaneseDateDisplay.monthDay(end))
    val hasPrevious = week.plusDays(-7) in bounds
    val hasNext = week.plusDays(7) in bounds
    val calendar = @Composable { range: String -> CalendarButton(range, spoken, onCalendar) }
    val modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)
    if (JapaneseDateDisplay.isEnglish(JapaneseDateDisplay.locale)) {
        val previous = @Composable { if (hasPrevious) WeekArrow(previous = true) { onMove(-7) } else Spacer(Modifier.size(48.dp)) }
        val next = @Composable { if (hasNext) WeekArrow(previous = false) { onMove(7) } else Spacer(Modifier.size(48.dp)) }
        FirstFitting(modifier, listOf({ WeekRow(previous, { calendar(full) }, next) }, { WeekRow(previous, { calendar(compact) }, next) }))
        return
    }
    val previous = @Composable { if (hasPrevious) WeekButton(tr("前週"), "timetable-week-previous") { onMove(-7) } }
    val next = @Composable { if (hasNext) WeekButton(tr("翌週"), "timetable-week-next") { onMove(7) } }
    FirstFitting(
        modifier,
        listOf(
            { WeekRow(previous, { calendar(full) }, next) },
            { WeekRow(previous, { calendar(compact) }, next) },
            {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    calendar(compact)
                    WeekRow(previous, { }, next)
                }
            },
        ),
    )
}

@Composable
private fun WeekRow(previous: @Composable () -> Unit, calendar: @Composable () -> Unit, next: @Composable () -> Unit) = Row(
    Modifier.fillMaxWidth(),
    horizontalArrangement = Arrangement.SpaceBetween,
    verticalAlignment = Alignment.CenterVertically,
) {
    Box { previous() }
    Box(Modifier.weight(1f, fill = false)) { calendar() }
    Box { next() }
}

@Composable
private fun WeekButton(title: String, tag: String, onClick: () -> Unit) =
    FilledTonalButton(onClick, Modifier.testTag(tag)) { Text(title, maxLines = 1, softWrap = false) }

@Composable
private fun WeekArrow(previous: Boolean, onClick: () -> Unit) = FilledTonalIconButton(
    onClick,
    Modifier.testTag(if (previous) "timetable-week-previous" else "timetable-week-next"),
) {
    if (previous) Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, tr("前週"))
    else Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, tr("翌週"))
}

@Composable
private fun CalendarButton(range: String, spoken: String, open: () -> Unit) {
    val hint = tr("カレンダーで表示する週を選びます")
    FilledTonalButton(
        open,
        Modifier.testTag("timetable-week-calendar").semantics {
            contentDescription = spoken
            onClick(label = hint, action = null)
        },
    ) {
        Icon(Icons.Default.DateRange, contentDescription = null, Modifier.size(18.dp))
        Spacer(Modifier.width(6.dp))
        Text(range, textAlign = TextAlign.Center)
    }
}

/** The regular timetable is the base; each layer over it has its own switch. */
@Composable
internal fun LayerToggles(
    changes: Boolean,
    onChanges: (Boolean) -> Unit,
    /** Null while the calendar link is off. */
    personalEvents: Boolean?,
    onPersonalEvents: (Boolean) -> Unit,
) = Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    LayerToggle(tr("timetable.layer.changes"), changes, "timetable-layer-changes", onChanges)
    if (personalEvents != null) LayerToggle(tr("個人予定"), personalEvents, "timetable-layer-personal", onPersonalEvents)
}

@Composable
private fun LayerToggle(title: String, shown: Boolean, tag: String, onChange: (Boolean) -> Unit) = FilterChip(
    selected = shown,
    onClick = { onChange(!shown) },
    label = { Text(title) },
    modifier = Modifier.testTag(tag),
    leadingIcon = if (shown) ({ Icon(Icons.Default.Check, contentDescription = null, Modifier.size(18.dp)) }) else null,
)

/** One line for all warnings of the week. It opens the reasons, their days and classes, and where to act. */
@Composable
internal fun WeekNotices(
    notices: List<TimetableWeekNotice>,
    expanded: Boolean,
    onExpanded: (Boolean) -> Unit,
    onAction: (TimetableWeekNotice.Action) -> Unit,
) = Column(Modifier.fillMaxWidth()) {
    val summaries = notices.mapNotNull { it.summary }
    if (summaries.isNotEmpty()) {
        val summary = summaries.singleOrNull() ?: tr("時間割の警告 %lld件", summaries.size)
        val state = if (expanded) tr("展開済み") else tr("折りたたみ")
        val hint = if (expanded) tr("警告の詳細を閉じます") else tr("対象の日とクラス、確認や復旧の方法を表示します")
        Row(
            Modifier.fillMaxWidth()
                .clickable(onClickLabel = hint, role = Role.Button) { onExpanded(!expanded) }
                .testTag("timetable-week-notice-disclosure")
                .semantics { stateDescription = state }
                .heightIn(min = 48.dp)
                .padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            InlineWarning(summary, Modifier.weight(1f))
            Icon(if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown, contentDescription = null)
        }
    }
    if (summaries.isEmpty() || expanded) {
        notices.forEachIndexed { index, notice ->
            notice.loading?.let { LoadingRow(it) }
            NoticeDetail(notice)
            // Notices with the same remedy share one row below the last of them.
            val action = notice.action
            if (action != null && notices.drop(index + 1).none { it.action == action }) NoticeAction(action, onAction)
        }
    }
}

@Composable
private fun NoticeAction(action: TimetableWeekNotice.Action, onAction: (TimetableWeekNotice.Action) -> Unit) {
    val modifier = Modifier.testTag("timetable-week-notice-action")
    when (action) {
        TimetableWeekNotice.Action.ReloadEvents, TimetableWeekNotice.Action.ReloadSpecials ->
            ButtonRow(action.title, modifier) { onAction(action) }
        else -> NavigationRow(action.title, modifier) { onAction(action) }
    }
}

@Composable
private fun NoticeDetail(notice: TimetableWeekNotice) = ListRow(Modifier.testTag(notice.id)) {
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    val small = MaterialTheme.typography.bodySmall
    if (notice.warning) {
        InlineWarning(notice.message)
    } else {
        Text(notice.message, color = quiet, style = if (notice.loading != null) small else MaterialTheme.typography.bodyMedium)
    }
    notice.scope?.let { Text(it, style = small, color = quiet) }
}

private val LocalDate.pickerMillis: Long get() = atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
private val Long.pickerDate: LocalDate get() = Instant.ofEpochMilli(this).atZone(ZoneOffset.UTC).toLocalDate()

/** Chooses a week by any of its days. Only the weeks within [bounds] can be chosen. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WeekPicker(week: LocalDate, bounds: ClosedRange<LocalDate>, onDismiss: () -> Unit, onWeek: (LocalDate) -> Unit) {
    val picker = rememberDatePickerState(
        initialSelectedDateMillis = week.coerceIn(bounds).pickerMillis,
        yearRange = bounds.start.year..bounds.endInclusive.plusDays(6).year,
        selectableDates = object : SelectableDates {
            override fun isSelectableDate(utcTimeMillis: Long) = utcTimeMillis.pickerDate.monday in bounds
        },
    )
    val day = picker.selectedDateMillis?.pickerDate
    val picked = day?.monday?.takeIf { it in bounds }
    val spoken = tr("timetable.weekPicker.confirm.accessibility")
    DatePickerDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(
                onClick = { picked?.let(onWeek) },
                Modifier.testTag("timetable-week-picker-confirm").semantics { contentDescription = spoken },
                enabled = picked != null,
            ) { Text(tr("この週へ移動")) }
        },
        dismissButton = { TextButton(onDismiss) { Text(tr("キャンセル")) } },
    ) {
        DatePicker(
            picker,
            title = { Text(tr("週を選ぶ"), Modifier.padding(start = 24.dp, end = 12.dp, top = 16.dp)) },
            headline = { Text(day?.let { JapaneseDateDisplay.full(it) }.orEmpty(), Modifier.padding(horizontal = 24.dp)) },
            showModeToggle = false,
        )
    }
}
