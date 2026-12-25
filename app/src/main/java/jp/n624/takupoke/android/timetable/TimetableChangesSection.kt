package jp.n624.takupoke.android.timetable

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import java.time.LocalDate
import jp.n624.takupoke.android.changes.ChangePendingWarning
import jp.n624.takupoke.android.changes.sectionHeader
import jp.n624.takupoke.android.shell.ButtonRow
import jp.n624.takupoke.android.shell.InlineWarning
import jp.n624.takupoke.android.shell.ListRow
import jp.n624.takupoke.android.shell.NavigationRow
import jp.n624.takupoke.core.changes.ChangeUnresolvedTargets
import jp.n624.takupoke.core.changes.changeDate
import jp.n624.takupoke.core.changes.changePeriod
import jp.n624.takupoke.core.common.SchoolDate
import jp.n624.takupoke.core.common.addingDays
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.mapping.ChangeComparison
import jp.n624.takupoke.core.mapping.ChangeListRow
import jp.n624.takupoke.core.special.TimetableDisplayText
import jp.n624.takupoke.core.timetable.ChangeRange
import jp.n624.takupoke.core.timetable.ChangeSelection
import jp.n624.takupoke.core.timetable.TimetableSchedule

/** The changes of [classes] in [range]; [week] is the shown week. */
class TimetableChangeList(
    val content: TimetableContent,
    val classes: List<String>,
    val range: ChangeRange,
    week: LocalDate,
) {
    private val presentation = content.presentation
    val hasAnalysis: Boolean = content.schedule.changes != null

    // By date, then by period number (「10限」 after 「9限」), then class.
    val rows: List<ChangeListRow> = classes
        .flatMap {
            val start = if (range == ChangeRange.week) week else content.today
            TimetableSchedule.changes(content.schedule.changes, it, range, content.today, start)
        }
        .filter { TimetableSchedule.shouldDisplay(it, content.international, content.matchedByRule) }
        .sortedWith(compareBy({ it.changeDate }, { it.firstPeriodNumber }, { it.period }, { it.displayClassName }))
        .let { ChangeListRow.rows(it, presentation::comparison) }

    val dates: List<Pair<String, List<ChangeListRow>>> =
        rows.groupBy { it.group.firstOrNull()?.changeDate.orEmpty() }.toSortedMap().toList()

    val pending: List<ChangeUnresolvedTargets> =
        if (classes.isEmpty()) emptyList() else content.schedule.changes?.pendingTargets(classes).orEmpty().filter { target ->
            val date = SchoolDate(iso8601 = target.date) ?: return@filter false
            when (range) {
                ChangeRange.today -> date >= content.today
                ChangeRange.week -> date >= week && date < week.addingDays(7)
                ChangeRange.all -> true
            }
        }

    fun parts(row: ChangeListRow): List<ChangeComparison.Part> =
        row.combinedParts ?: presentation.comparison(row.group.first()).summaryParts

    /** A row for several classes opens like any other; the detail lists the other classes. */
    fun selection(row: ChangeListRow): ChangeSelection = content.changeSelection(row.group.first(), classes)
        .copy(additionalAffiliations = row.group.drop(1).map { content.changeSelection(it, classes) })
}

/** The settings and actions of the changes list. */
class ChangeListControls(
    val savedClasses: List<String>,
    /** The list has its own classes instead of the timetable's. */
    val ownClasses: Boolean,
    val someUnavailable: Boolean,
    /** The week's own warning already tells about the pending changes. */
    val hidesPending: Boolean,
    val onRange: (ChangeRange) -> Unit,
    val onChooseClasses: () -> Unit,
    val onResetClasses: () -> Unit,
    val onOpenMaterial: () -> Unit,
    val onOpen: (ChangeSelection) -> Unit,
)

internal fun LazyListScope.changesSection(list: TimetableChangeList, controls: ChangeListControls) {
    sectionHeader(tr("時間割変更一覧"))
    item("change-list-controls") { ChangeListHead(list, controls) }
    list.dates.forEach { (date, rows) ->
        item("change-date-$date") {
            Text(
                TimetableDisplayText.changeDate(rows.first().group.first()),
                Modifier.padding(horizontal = 16.dp, vertical = 8.dp).testTag("change-list-date-$date").semantics { heading() },
                style = MaterialTheme.typography.titleSmall,
            )
        }
        items(rows.size, key = { "change-$date-$it" }) { index -> ChangeRow(list, rows[index], controls.onOpen) }
    }
}

@Composable
private fun ChangeListHead(list: TimetableChangeList, controls: ChangeListControls) = Column(Modifier.fillMaxWidth()) {
    RangePicker(list.range, controls.onRange)
    val classes = if (controls.savedClasses.isEmpty()) tr("未選択") else TimetableDisplayText.classNames(controls.savedClasses)
    NavigationRow(tr("対象クラス"), Modifier.testTag("change-class-selection"), value = classes, onClick = controls.onChooseClasses)
    if (controls.ownClasses) {
        if (controls.someUnavailable) {
            ListRow { InlineWarning(tr("保存した対象クラスの一部は現在の資料にありません。選択は保持しています。")) }
        }
        ButtonRow(tr("時間割設定に戻す"), Modifier.testTag("change-class-reset"), onClick = controls.onResetClasses)
    }
    if (!controls.hidesPending && list.pending.isNotEmpty()) {
        ListRow { ChangePendingWarning(list.pending, "change-list-pending-targets") }
    }
    if (list.classes.isEmpty()) {
        QuietRow(tr("対象クラスを選んでください。"))
    } else if (!list.hasAnalysis) {
        // With changes shown, the week's warnings lead to the material.
        if (!list.content.includesChanges) NavigationRow(tr("時間割変更の資料を確認"), onClick = controls.onOpenMaterial)
    } else if (list.rows.isEmpty() && list.pending.isEmpty()) {
        QuietRow(tr("この範囲の時間割変更はありません。"))
    }
}

@Composable
internal fun QuietRow(text: String, modifier: Modifier = Modifier) =
    ListRow(modifier) { Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant) }

@Composable
private fun RangePicker(range: ChangeRange, onRange: (ChangeRange) -> Unit) {
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        ChangeRange.entries.forEachIndexed { index, option ->
            SegmentedButton(
                selected = option == range,
                onClick = { onRange(option) },
                shape = SegmentedButtonDefaults.itemShape(index, ChangeRange.entries.size),
                modifier = Modifier.testTag("change-range-${option.name}"),
            ) { Text(option.title) }
        }
    }
}

@Composable
private fun ChangeRow(list: TimetableChangeList, row: ChangeListRow, open: (ChangeSelection) -> Unit) {
    val change = row.group.first()
    val period = if (change.period.isEmpty()) tr("時限未記載") else TimetableDisplayText.changePeriod(change)
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    val small = MaterialTheme.typography.bodySmall
    Column(
        Modifier.fillMaxWidth()
            .clickable(role = Role.Button) { open(list.selection(row)) }
            .testTag("change-list-row")
            .heightIn(min = 48.dp)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
    ) {
        Text(tr("%@ · %@", TimetableDisplayText.classNames(row.group.map { it.displayClassName }), period), style = small, color = quiet)
        Text(summary(list.parts(row)))
        if (change.retainedFrom != null) Text(tr("前回結果・対象クラス確認待ち"), style = small, color = quiet)
        if (change.detailPeriods == null) Text(tr("時間割・ホームに未反映"), style = small, color = quiet)
        row.notes.forEach { Text(TimetableDisplayText.kana(it), style = small, color = quiet) }
    }
}

/** The row's parts in one text, the emphasized ones bold. */
internal fun summary(parts: List<ChangeComparison.Part>): AnnotatedString = buildAnnotatedString {
    parts.forEachIndexed { index, part ->
        val text = TimetableDisplayText.kana(part.text)
        if (part.emphasized) withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(text) } else append(text)
        if (index < parts.lastIndex) append(ChangeComparison.separator(part))
    }
}
