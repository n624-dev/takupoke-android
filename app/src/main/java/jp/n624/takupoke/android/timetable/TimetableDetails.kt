package jp.n624.takupoke.android.timetable

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.time.Instant
import jp.n624.takupoke.android.changes.BackButton
import jp.n624.takupoke.android.changes.ChangeAllTargetFields
import jp.n624.takupoke.android.links.SyllabusOpenSection
import jp.n624.takupoke.android.shell.DisclosureGroup
import jp.n624.takupoke.android.shell.FormContent
import jp.n624.takupoke.android.shell.InlineWarning
import jp.n624.takupoke.android.shell.LabeledContent
import jp.n624.takupoke.android.shell.ListRow
import jp.n624.takupoke.android.shell.NavigationHost
import jp.n624.takupoke.android.shell.NavigationRow
import jp.n624.takupoke.android.shell.Navigator
import jp.n624.takupoke.android.shell.Section
import jp.n624.takupoke.core.changes.ChangeTimestamp
import jp.n624.takupoke.core.changes.ScheduleChange
import jp.n624.takupoke.core.changes.changeDate
import jp.n624.takupoke.core.changes.changeKind
import jp.n624.takupoke.core.changes.changePeriod
import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.mapping.ChangeComparison
import jp.n624.takupoke.core.special.TimetableDisplayText
import jp.n624.takupoke.core.timetable.ChangeSelection
import jp.n624.takupoke.core.timetable.LessonSelection
import jp.n624.takupoke.core.timetable.SpecialSelection

/** The one lesson or change whose details are open. */
sealed interface TimetableDetail {
    data class Lesson(val selection: LessonSelection) : TimetableDetail
    data class Special(val selection: SpecialSelection) : TimetableDetail
    data class Change(val selection: ChangeSelection) : TimetableDetail
}

/** The details over the screen. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TimetableDetailSheet(detail: TimetableDetail, content: TimetableContent, onClose: () -> Unit) {
    ModalBottomSheet(onClose, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), dragHandle = null) {
        TimetableDetailView(detail, content, onClose)
    }
}

/** The details in a sheet or in the side pane. */
@Composable
fun TimetableDetailView(detail: TimetableDetail, content: TimetableContent, onClose: () -> Unit, modifier: Modifier = Modifier) {
    val close = @Composable {
        IconButton(onClose, Modifier.testTag("timetable-detail-close")) { Icon(Icons.Default.Close, tr("閉じる")) }
    }
    when (detail) {
        // The subject of the syllabus opens above the lesson, in the same sheet or pane.
        is TimetableDetail.Lesson -> NavigationHost(remember(detail) { Navigator() }) {
            DetailScreen(tr("授業詳細"), modifier, close) { LessonDetail(detail.selection, content) }
        }
        is TimetableDetail.Special -> DetailScreen(tr("授業詳細"), modifier, close) { SpecialDetail(detail.selection, content) }
        is TimetableDetail.Change -> {
            // The same change as it applies to another class of its row.
            var affiliation by remember(detail) { mutableStateOf<ChangeSelection?>(null) }
            val shown = affiliation
            val back = @Composable { BackButton { affiliation = null } }
            BackHandler(enabled = shown != null) { affiliation = null }
            // Each page starts at its top.
            key(shown) {
                DetailScreen(tr("時間割変更"), modifier, if (shown == null) close else back) {
                    ChangeDetail(shown ?: detail.selection, content) { affiliation = it }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DetailScreen(title: String, modifier: Modifier, navigationIcon: @Composable () -> Unit, content: @Composable ColumnScope.() -> Unit) =
    Scaffold(
        modifier,
        topBar = { TopAppBar(title = { Text(title, Modifier.semantics { heading() }) }, navigationIcon = navigationIcon) },
    ) { padding -> FormContent(Modifier.padding(padding).testTag("timetable-detail"), content) }

private fun written(value: String): String = if (value.isEmpty()) tr("記載なし") else TimetableDisplayText.continuous(value)

private fun timestamp(value: Instant): String = JapaneseDateDisplay.savedTimestamp(ChangeTimestamp.japan(value))

@Composable
private fun Caption(text: String, modifier: Modifier = Modifier) = ListRow(modifier) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun Warning(message: String) = ListRow { InlineWarning(message) }

@Composable
private fun SourceText(text: String) = ListRow { SelectionContainer { Text(text) } }

@Composable
private fun LessonDetail(selection: LessonSelection, content: TimetableContent) {
    val lesson = selection.lesson
    val names = content.lessonNames(lesson)
    Section(tr("通常の授業")) {
        LabeledContent(tr("日付"), JapaneseDateDisplay.full(selection.date))
        LabeledContent(tr("クラス"), TimetableDisplayText.classNames(selection.classNames.ifEmpty { listOf(lesson.className) }))
        LabeledContent(tr("時限"), TimetableDisplayText.periodLabel(selection.startPeriod, selection.endPeriod))
        val time = content.schedule.normalTime(selection.startPeriod, selection.endPeriod, selection.date)
        LabeledContent(tr("時刻"), TimetableDisplayText.clockRange(time))
        LabeledContent(tr("科目"), TimetableDisplayText.continuous(names.detailSubject))
        LabeledContent(tr("教員"), written(names.detailTeacher))
        LabeledContent(tr("教室"), written(names.detailRoom))
        if (selection.showsOriginalCells) {
            DisclosureGroup(tr("元のセルの記載")) {
                for ((text, periods) in selection.originalCells) {
                    if (selection.originalCells.size > 1) Caption(TimetableDisplayText.periodListLabel(periods))
                    SourceText(TimetableDisplayText.kana(text))
                }
            }
        }
    }
    SyllabusOpenSection(names.detailSubject, lesson.className, selection.date)
}

@Composable
private fun SpecialDetail(selection: SpecialSelection, content: TimetableContent) {
    val lesson = selection.item.lesson
    val names = content.lessonNames(selection.item)
    Section(selection.item.kind.title) {
        LabeledContent(tr("日付"), JapaneseDateDisplay.full(iso8601 = lesson.date))
        LabeledContent(tr("クラス"), TimetableDisplayText.classNames(selection.classNames.ifEmpty { listOf(lesson.className) }))
        LabeledContent(tr("時限"), TimetableDisplayText.periodLabel(selection.startPeriod, selection.endPeriod))
        selection.timeRange?.let { LabeledContent(tr("時刻"), TimetableDisplayText.clockRange(it)) }
        LabeledContent(tr("科目"), TimetableDisplayText.continuous(names.detailSubject))
        LabeledContent(tr("教員"), written(names.detailTeacher))
        LabeledContent(tr("教室"), written(names.detailRoom))
        DisclosureGroup(tr("元のセルの記載")) {
            for ((lines, periods) in selection.originalCells) {
                if (selection.originalCells.size > 1) Caption(TimetableDisplayText.periodListLabel(periods))
                SourceText(TimetableDisplayText.kana(lines.joinToString("\n")))
            }
        }
    }
}

@Composable
private fun ChangeDetail(selection: ChangeSelection, content: TimetableContent, openAffiliation: (ChangeSelection) -> Unit) {
    val change = selection.change
    Section(tr("変更内容")) { ChangeFields(change, content) }
    if (selection.additionalAffiliations.isNotEmpty()) {
        Section(tr("共通の変更の適用先")) {
            val classes = listOf(change.displayClassName) + selection.additionalAffiliations.map { it.change.displayClassName }
            ListRow { Text(TimetableDisplayText.classNames(classes)) }
            selection.additionalAffiliations.forEach { affiliation ->
                NavigationRow(tr("%@の適用内容", TimetableDisplayText.className(affiliation.change.displayClassName))) {
                    openAffiliation(affiliation)
                }
            }
        }
    }
    val groups = selection.comparison.groups
    groups.forEach { group -> ComparisonGroup(change, selection.comparison, group, needsPeriods = groups.size > 1) }
    if (change.reason != null || change.displayedNote.isNotEmpty()) {
        Section(tr("変更理由・備考")) { ReasonFields(change) }
    }
    Section(tr("更新情報")) { UpdateFields(change, content) }
    Section {
        DisclosureGroup(tr("元の記載")) {
            if (change.beforeSubject.isNotEmpty()) LabeledContent(tr("変更前"), change.beforeSubject)
            if (change.afterSubject.isNotEmpty()) LabeledContent(tr("変更後"), change.afterSubject)
            if (change.rawText.isNotEmpty()) SourceText(change.originalForDisplay)
        }
    }
    if (selection.relatedChanges.isNotEmpty()) {
        Section(tr("同じ時限のほかの変更"), Modifier.testTag("change-detail-related")) {
            selection.relatedChanges.forEach { RelatedChange(it, change, content) }
        }
    }
}

@Composable
private fun ChangeFields(change: ScheduleChange, content: TimetableContent) {
    if (change.retainedFrom != null) Warning(tr("現在の変更表で対象を確認中です。この変更は前回の確定済み結果です。"))
    LabeledContent(tr("日付"), TimetableDisplayText.changeDate(change))
    LabeledContent(tr("クラス"), TimetableDisplayText.className(change.displayClassName))
    val allTargets = change.allTargets
    val explicitTargets = change.explicitTargets
    if (allTargets != null) {
        ChangeAllTargetFields(allTargets)
    } else if (explicitTargets != null) {
        LabeledContent(tr("元のファイルの行の対象クラス"), TimetableDisplayText.classNames(explicitTargets))
    }
    LabeledContent(tr("時限"), TimetableDisplayText.changePeriod(change))
    if (change.detailPeriods == null) Warning(tr("対象時限を特定できないため、時間割とホームには反映していません。"))
    val times = remember(change, content) { content.schedule.changeTimeRanges(change) }
    if (times.any { it != null }) {
        times.forEach { LabeledContent(tr("時刻"), it?.let(TimetableDisplayText::clockRange) ?: tr("時刻未確認")) }
    }
    if (change.personallyEdited == true) Caption(tr("個人修正を反映"))
}

@Composable
private fun ComparisonGroup(
    change: ScheduleChange,
    comparison: ChangeComparison,
    group: ChangeComparison.Group,
    needsPeriods: Boolean,
) {
    val numbers = group.periods.joinToString(tr("・"))
    fun title(heading: String) = if (needsPeriods) tr("%@限　%@", numbers, heading) else heading
    when {
        // The lesson stays as it is; only its room changes.
        change.isRoomChange -> Section(title(tr("対象の授業"))) {
            group.pairs.filter { it.field != ChangeComparison.Field.room }.forEach { pair ->
                PairValue(pair, pair.after.ifEmpty { pair.before }, showsSource = pair.after == pair.before)
            }
            val room = group.pairs.firstOrNull { it.field == ChangeComparison.Field.room }?.after.orEmpty()
            if (room.isNotEmpty()) LabeledContent(tr("変更後の教室"), TimetableDisplayText.kana(room), Modifier.testTag("change-detail-room"))
        }
        change.kind == ScheduleChange.Kind.unclassified -> Section(title(comparison.heading)) {
            group.pairs.forEach { PairValue(it, it.after.ifEmpty { it.before }, showsSource = false) }
        }
        change.isCancellation || change.isMakeup -> Section(title(comparison.heading)) {
            group.pairs.forEach { pair ->
                val printedElsewhere = pair.before.isEmpty() && pair.field != ChangeComparison.Field.subject
                val value = if (change.isMakeup || printedElsewhere) pair.after else pair.before
                PairValue(pair, value, showsSource = change.isCancellation)
            }
        }
        else -> {
            val changed = group.pairs.filter { it.changed }
            if (changed.isNotEmpty()) Section(title(tr("変更した項目"))) { changed.forEach { ChangeFieldRow(it) } }
            // Items written nowhere are not listed as blanks.
            val remaining = group.pairs.filter { !it.changed && (it.before.isNotEmpty() || it.after.isNotEmpty()) }
            if (remaining.isNotEmpty()) Section(title(tr("その他の授業情報"))) { remaining.forEach { ChangeFieldRow(it) } }
        }
    }
    if (group.unresolved.isNotEmpty()) {
        Section(tr("変更前の候補")) {
            group.unresolved.forEach { base ->
                ListRow {
                    Text(tr("%@限　%@", numbers, base.source.title), style = MaterialTheme.typography.bodySmall)
                    val names = listOf(base.names.detailSubject, base.names.detailTeacher, base.names.detailRoom)
                    Text(names.filter { it.isNotEmpty() }.joinToString("　"))
                }
            }
        }
    }
}

@Composable
private fun PairValue(pair: ChangeComparison.Pair, value: String, showsSource: Boolean) {
    if (value.isEmpty()) return
    LabeledContent(pair.field.title, TimetableDisplayText.kana(value))
    val source = pair.source
    if (showsSource && source != null) Caption(tr("%@から補完", source.title))
}

/** Before and after side by side, or below each other with a large text size. */
@Composable
internal fun ChangeFieldRow(pair: ChangeComparison.Pair) {
    val none = tr("記載なし")
    val before = if (pair.before.isEmpty()) none else TimetableDisplayText.kana(pair.before)
    val after = if (pair.after.isEmpty()) none else TimetableDisplayText.kana(pair.after)
    val same = pair.before == pair.after
    val spoken = if (same) tr("%@、%@", pair.field.title, before) else tr("%@、変更前、%@、変更後、%@", pair.field.title, before, after)
    val source = pair.source?.let { tr("変更前は%@から補完", it.title) }
    ListRow(
        Modifier.testTag("change-detail-${pair.field.name}").clearAndSetSemantics {
            contentDescription = spoken
            if (source != null) stateDescription = source
        },
    ) {
        if (same) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(pair.field.title, Modifier.weight(1f))
                Text(before, Modifier.weight(1f, fill = false), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            Text(pair.field.title, style = MaterialTheme.typography.titleSmall)
            val old = @Composable { modifier: Modifier -> SideValue(tr("変更前"), before, bold = false, modifier) }
            val new = @Composable { modifier: Modifier -> SideValue(tr("変更後"), after, bold = pair.changed, modifier) }
            if (LocalDensity.current.fontScale >= 1.6f) {
                old(Modifier)
                new(Modifier)
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    old(Modifier.weight(1f))
                    new(Modifier.weight(1f))
                }
            }
        }
        if (source != null) {
            Text(source, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun SideValue(title: String, value: String, bold: Boolean, modifier: Modifier) = Column(modifier) {
    Text(title, style = MaterialTheme.typography.bodySmall)
    Text(value, fontWeight = if (bold) FontWeight.Bold else null)
}

@Composable
private fun ReasonFields(change: ScheduleChange) {
    change.reason?.let { reason ->
        LabeledContent(tr("変更理由"), reason)
        val source = change.reasonSource
        Caption(
            when {
                change.personalReason == true -> tr("個人修正")
                source != null -> tr("元の資料の「%@」", source)
                else -> tr("元の資料")
            },
        )
    }
    if (change.displayedNote.isNotEmpty()) LabeledContent(tr("備考"), TimetableDisplayText.kana(change.displayedNote))
}

@Composable
private fun UpdateFields(change: ScheduleChange, content: TimetableContent) {
    change.updated?.let { row ->
        val title = if (row.hasTime) tr("この変更の更新日時") else tr("この変更の更新日")
        LabeledContent(title, JapaneseDateDisplay.savedTimestamp(row.display))
        Caption(if (change.personalUpdate == true) tr("個人修正") else tr("元の資料"))
    }
    val previous = change.retainedFrom
    if (previous != null) {
        LabeledContent(tr("前回結果の資料"), previous.sourceName)
        LabeledContent(tr("前回結果の解析日時"), timestamp(previous.parsedAt))
        previous.sourceModifiedAt?.let { LabeledContent(tr("前回結果の元ファイル更新日時"), timestamp(it)) }
    } else {
        content.presentation.displayedSourceDate?.let { LabeledContent(tr("元ファイルの更新日時"), timestamp(it)) }
        content.schedule.changes?.parsedAt?.let { LabeledContent(tr("端末での解析日時"), timestamp(it)) }
    }
}

@Composable
private fun RelatedChange(related: ScheduleChange, change: ScheduleChange, content: TimetableContent) = ListRow {
    val names = content.changeNames(related)
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    val small = MaterialTheme.typography.bodySmall
    Text(TimetableDisplayText.changeKind(related).ifEmpty { tr("授業・行事") }, style = MaterialTheme.typography.titleSmall)
    related.retainedFrom?.let { previous ->
        Text(tr("前回結果・参考"), style = small, color = quiet)
        Text(previous.sourceName + "・" + timestamp(previous.parsedAt), style = small, color = quiet)
    }
    if (related.displayClassName != change.displayClassName) Text(TimetableDisplayText.className(related.displayClassName), style = small)
    Text(tr("時限：%@", TimetableDisplayText.changePeriod(related)))
    val before = names.before.detailSubject
    val after = names.after.detailSubject
    if (before.isNotEmpty()) Text(tr("変更前：%@", TimetableDisplayText.kana(before)))
    if (after.isNotEmpty()) Text(tr("変更後：%@", TimetableDisplayText.kana(after)))
    if (related.rawText.isNotEmpty()) {
        SelectionContainer { Text(tr("元の記載：%@", related.originalForDisplay), style = small, color = quiet) }
    }
}
