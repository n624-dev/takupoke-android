package jp.n624.takupoke.android.recovery

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import java.time.LocalDate
import jp.n624.takupoke.android.pdf.SavedPDFView
import jp.n624.takupoke.android.shell.ButtonRow
import jp.n624.takupoke.android.shell.FormScreen
import jp.n624.takupoke.android.shell.InlineWarning
import jp.n624.takupoke.android.shell.LabeledContent
import jp.n624.takupoke.android.shell.ListRow
import jp.n624.takupoke.android.shell.LoadingRow
import jp.n624.takupoke.android.shell.LocalNavigator
import jp.n624.takupoke.android.shell.PickerRow
import jp.n624.takupoke.android.shell.Section
import jp.n624.takupoke.android.shell.ToggleRow
import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.common.Preference
import jp.n624.takupoke.core.common.PreferenceStore
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.pdf.PDFClassAssignment
import jp.n624.takupoke.core.recovery.PDFRecoveryCoordinator
import jp.n624.takupoke.core.recovery.PDFRecoveryState
import jp.n624.takupoke.core.recovery.RecoveryCell
import jp.n624.takupoke.core.recovery.RecoveryDocumentKind
import jp.n624.takupoke.core.recovery.RecoveryField
import jp.n624.takupoke.core.recovery.RecoveryManualComparison
import jp.n624.takupoke.core.recovery.RecoveryPreview
import jp.n624.takupoke.core.recovery.RecoveryValueState
import jp.n624.takupoke.core.recovery.RecoveredCell
import jp.n624.takupoke.core.recovery.clock
import jp.n624.takupoke.core.special.TimetableDisplayText
import kotlinx.coroutines.flow.Flow

/** The iOS key of the setting. Off until the user turns it on. */
val PreferenceStore.usePDFRecovery: Preference<Boolean> get() = boolean("useAiFeatures")

/** For the settings screen. */
@Composable
fun PDFRecoverySettingSection(setting: Preference<Boolean>) {
    val enabled by setting.flow.collectAsState()
    Section(footer = tr("通常の解析で読み取れない時間割を、手動で開始して別の方法で読み直します。結果は、内容を確認して採用するまで反映されません。")) {
        ToggleRow(tr("PDFの復旧を使用する"), enabled) { setting.value = it }
    }
}

/** @param selection changes whenever a file is selected, removed or saved. */
@Composable
fun PDFRecoveryView(
    kind: RecoveryDocumentKind,
    coordinator: PDFRecoveryCoordinator,
    setting: Preference<Boolean>,
    selection: Flow<Any>,
) {
    val navigator = LocalNavigator.current
    val state by coordinator.state.collectAsState()
    val enabled by setting.flow.collectAsState()
    var showsSource by remember { mutableStateOf(false) }
    val file = (state.preview?.source ?: state.failedSource)?.file

    LaunchedEffect(selection) { selection.collect { coordinator.invalidateIfSourceChanged() } }
    LaunchedEffect(state.preview?.id) { showsSource = false }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        showsSource = false
        coordinator.cancel()
    }
    // Kept here, so that looking at the original does not change the chosen class.
    val selectedClass = remember(state.preview?.id) { mutableStateOf(state.preview?.document?.classes?.firstOrNull().orEmpty()) }
    if (showsSource && file != null) {
        BackHandler { showsSource = false }
        SavedPDFView(file, tr("元のPDF")) { showsSource = false }
        return
    }
    fun close() {
        coordinator.cancel()
        navigator.pop()
    }
    BackHandler { close() }
    FormScreen(title(kind), close = ::close) {
        Section { Status(kind, coordinator, state, enabled) }
        val preview = state.preview
        val failure = state.failure
        val ending = kind in state.endingRecovery
        if (preview != null) {
            Preview(preview, state, selectedClass, enabled && !state.running, showSource = { showsSource = true }, adopt = coordinator::adopt)
        } else if (failure != null) {
            if (failure.canRestartRecovery || file != null) Section {
                if (failure.canRestartRecovery) {
                    ButtonRow(tr("復旧を最初からやり直す"), enabled = enabled && !ending) { coordinator.start(kind) }
                }
                if (file != null) ButtonRow(tr("元のPDFを確認")) { showsSource = true }
            }
        } else if (!state.running && !ending) {
            Section { ButtonRow(tr("端末内で復旧を開始"), enabled = enabled) { coordinator.start(kind) } }
        }
    }
}

private fun title(kind: RecoveryDocumentKind): String = when (kind) {
    RecoveryDocumentKind.timetable -> tr("時間割の復旧")
    RecoveryDocumentKind.exam -> tr("試験時間割の復旧")
    RecoveryDocumentKind.`return` -> tr("試験返却時間割の復旧")
}

@Composable
private fun ColumnScope.Status(
    kind: RecoveryDocumentKind,
    coordinator: PDFRecoveryCoordinator,
    state: PDFRecoveryState,
    enabled: Boolean,
) {
    val wait by coordinator.wait.collectAsState()
    val failure = state.failure
    when {
        kind in wait.notEnding ->
            InlineWarning(tr("中止した処理がまだ終わっていません。アプリを終了してから、開き直してください。保存済みの内容は変わりません。"))
        kind in state.endingRecovery -> ListRow { Text(tr("中止しました。端末内復旧の終了を待っています。")) }
        state.running -> {
            LoadingRow(state.status, cancel = coordinator::cancel)
            if (wait.takingLong) {
                ListRow { Text(tr("時間がかかっています。このまま続けるか、中止するかを選んでください。")) }
                ButtonRow(tr("このまま続ける")) { coordinator.continueWaiting() }
            }
        }
        failure != null -> InlineWarning(failure.message)
        !enabled -> ListRow { Text(tr("設定の「PDFの復旧を使用する」をオンにすると、このPDFを別の方法で読み直せます。")) }
        else -> ListRow { Text(state.status.ifEmpty { tr("復旧を開始してください。") }) }
    }
}

@Composable
private fun Preview(
    preview: RecoveryPreview,
    state: PDFRecoveryState,
    chosenClass: MutableState<String>,
    canAdopt: Boolean,
    showSource: () -> Unit,
    adopt: () -> Unit,
) {
    val document = preview.document
    Section(tr("採用する資料全体")) {
        LabeledContent(tr("年度"), JapaneseDateDisplay.schoolYear(document.schoolYear))
        document.term?.let { LabeledContent(tr("学期"), it) }
        LabeledContent(tr("対象"), tr("%lldクラス・%lld日分", document.classes.size, document.days.size))
        ListRow { Caption(tr("選択クラスだけでなく、以下の資料全体を採用します。元のPDFと読み取り結果を確認してください。")) }
        ButtonRow(tr("元のPDFを確認"), onClick = showSource)
    }
    Section(tr("前回の結果からの変更")) { Changes(state, document.kind) }
    var selectedClass by chosenClass
    val results = remember(preview.id) { preview.result.cells.associateBy { it.cellId } }
    Section(tr("読み取り結果")) {
        PickerRow(tr("クラス"), document.classes, selectedClass, TimetableDisplayText::className) { selectedClass = it }
        for (cell in document.cells.filter { it.slots.firstOrNull()?.className == selectedClass }) {
            results[cell.id]?.let { ListRow { Cell(preview, cell, it) } }
        }
    }
    Section { ButtonRow(tr("この資料全体の結果を使用"), enabled = canAdopt, onClick = adopt) }
}

@Composable
private fun Cell(preview: RecoveryPreview, cell: RecoveryCell, result: RecoveredCell) {
    val slot = cell.slots.first()
    val periods = cell.slots.map { it.period }.sorted()
    Text(
        "${day(preview.document.kind, slot.day)} · ${TimetableDisplayText.periodListLabel(periods)}",
        style = MaterialTheme.typography.titleSmall,
    )
    if (result.state == RecoveryValueState.empty) Caption(tr("空欄"))
    for (lesson in result.lessons) {
        Text(lesson.subject.value)
        val destination = PDFClassAssignment.destination(slot.className, lesson.subject.value)
        if (destination != slot.className) Caption(tr("保存先クラス") + ": " + TimetableDisplayText.className(destination))
        Caption(tr("教員: %@ / 教室: %@", shown(lesson.teacher), shown(lesson.room)))
    }
    preview.document.clock(slot.day, periods.first(), periods.last())?.let { Caption(TimetableDisplayText.clockRange(it)) }
}

@Composable
private fun Changes(state: PDFRecoveryState, kind: RecoveryDocumentKind) {
    val comparison = state.comparison
    if (comparison?.available != true) {
        ListRow { Text(tr("前回の結果と比較できないため、変更箇所は表示していません。")) }
        return
    }
    state.previousDate?.let { LabeledContent(tr("比較した前回の解析"), JapaneseDateDisplay.dateTime(it)) }
    ListRow {
        Text(
            if (comparison.changes.isEmpty()) tr("比較できる本文に変更はありません。")
            else tr("本文の変更: %lld箇所", comparison.changes.size),
        )
    }
    for (change in comparison.changes) ListRow {
        val slot = change.slot
        Text(
            "${TimetableDisplayText.className(slot.className)} · ${day(kind, slot.day)} · ${TimetableDisplayText.periodLabel(slot.period)}",
            style = MaterialTheme.typography.titleSmall,
        )
        Text(tr("前回: %@", lessons(change.before)))
        Text(tr("今回: %@", lessons(change.after)))
    }
}

@Composable
private fun Caption(text: String) =
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

private fun shown(field: RecoveryField): String = if (field.state == RecoveryValueState.empty) tr("記載なし") else field.value

private fun lessons(values: List<RecoveryManualComparison.Lesson>): String {
    if (values.isEmpty()) return tr("空欄")
    return values.joinToString("\n") { lesson ->
        val teacher = lesson.teacher.ifEmpty { tr("記載なし") }
        val room = lesson.room.ifEmpty { tr("記載なし") }
        val periods = TimetableDisplayText.periodLabel(lesson.spanStart, lesson.spanEnd)
        val time = lesson.time
        if (time == null) tr("%@ / 教員: %@ / 教室: %@ / %@", lesson.subject, teacher, room, periods)
        else tr("%@ / 教員: %@ / 教室: %@ / %@ / %@", lesson.subject, teacher, room, periods, TimetableDisplayText.clockRange(time))
    }
}

/** Timetables number the weekdays from Monday, as 1 January 2024 was; the others give dates. */
private fun day(kind: RecoveryDocumentKind, value: String): String =
    if (kind == RecoveryDocumentKind.timetable) value.toIntOrNull()?.let { JapaneseDateDisplay.fullWeekday(LocalDate.of(2024, 1, it)) } ?: value
    else JapaneseDateDisplay.full(iso8601 = value)
