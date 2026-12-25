package jp.n624.takupoke.android.changes

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import jp.n624.takupoke.android.shell.DisclosureGroup
import jp.n624.takupoke.android.shell.LabeledContent
import jp.n624.takupoke.android.shell.LoadingRow
import jp.n624.takupoke.android.status.StatusRow
import jp.n624.takupoke.android.status.copyPrivately
import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.pdf.PDFDisplayText
import jp.n624.takupoke.core.recovery.RecoveryJobState
import jp.n624.takupoke.core.special.SpecialScheduleAnalysis
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.special.SpecialScheduleLesson
import jp.n624.takupoke.core.special.SpecialScheduleRecord
import jp.n624.takupoke.core.special.SpecialScheduleSource
import jp.n624.takupoke.core.special.TimetableDisplayText
import jp.n624.takupoke.core.status.StatusPresentation

internal data class SpecialAnalysisState(
    val kind: SpecialScheduleKind,
    val source: SpecialScheduleSource?,
    val record: SpecialScheduleRecord?,
    val status: StatusPresentation,
    val operation: OperationState = OperationState(),
    val acquisitionFailure: String? = null,
    val hasSelectedPDF: Boolean = false,
    val hasAnalysisPDF: Boolean = false,
    val canRemoveSelection: Boolean = false,
)

internal class SpecialAnalysisActions(
    val analyze: () -> Unit = {},
    val refresh: () -> Unit = {},
    val chooseFile: () -> Unit = {},
    val cancel: () -> Unit = {},
    val showSelectedPDF: () -> Unit = {},
    val showAnalysisPDF: () -> Unit = {},
    val removeSelection: () -> Unit = {},
    val openLesson: (SpecialScheduleLesson) -> Unit = {},
    /** null when recovery on this device is not available. */
    val recover: (() -> Unit)? = null,
)

/** The file of the exam or exam-return timetable, its analysis and the lessons that were read. */
@Composable
internal fun SpecialScheduleAnalysisContent(
    state: SpecialAnalysisState,
    actions: SpecialAnalysisActions,
    parts: FileCheckParts,
    onBack: () -> Unit,
) {
    val source = state.source
    val record = state.record
    val operation = state.operation
    val separatePDF = state.hasAnalysisPDF && (!state.hasSelectedPDF || record?.digest != source?.digest)
    var confirmingRemoval by rememberSaveable { mutableStateOf(false) }
    DetailPage(state.kind.title, onBack, actions = { AnalyzeButton(!operation.busy && source != null, actions.analyze) }) {
        section(tr("状態"), "material-state-section") {
            StatusRow(
                source?.originalName ?: record?.originalName ?: state.kind.title,
                state.status.omittingRepeatedDetail(state.acquisitionFailure),
                modifier = rowModifier,
            )
            OperationRows(operation, actions.cancel)
            state.acquisitionFailure?.let { WarningRow(it) }
            if (operation.lastOperationWasCancelled) SecondaryText(tr("前回の処理を中止しました。"))
            source?.failure?.let { PDFAnalysisFailureRows(it, hasPreviousAnalysis = record != null) }
        }
        val job = source?.recoveryJob
        if (job != null && job.pdfHash == source.digest && job.state == RecoveryJobState.pending) {
            section(tr("復旧")) { RecoveryRows(actions.recover, operation.busy) }
        }
        if (source != null) {
            val notice = tr("ファイルの自動更新確認には、このPDFをもう一度選んでください。").takeIf { source.grant == null }
            fileInformation(source.byteCount, source.lastAcquiredAt ?: source.acquiredAt, source.lastCheckedAt, null, parts, notice)
        }
        section(tr("操作"), "material-actions-section") {
            val canRefresh = operation.idle && source?.grant != null
            parts.check(!canRefresh)
            ActionRow(tr("同じファイルを再取得"), enabled = canRefresh, onClick = actions.refresh)
            ActionRow(
                tr(if (separatePDF) "選択中のPDFを見る" else "保存済みのPDFを見る"),
                Modifier.testTag("material-show-pdf"),
                enabled = operation.ready && state.hasSelectedPDF,
                onClick = actions.showSelectedPDF,
            )
            ActionRow(
                tr("ファイルを選び直す"),
                enabled = operation.idle,
                accessibilityLabel = tr("%@のファイルを選び直す", state.kind.title),
                onClick = actions.chooseFile,
            )
            if (source != null) {
                ActionRow(
                    tr("選択を解除"),
                    Modifier.testTag("special-remove-selection"),
                    enabled = state.canRemoveSelection,
                    destructive = true,
                ) { confirmingRemoval = true }
            }
        }
        if (record != null) {
            val analysis = record.analysis
            section(tr("解析結果"), "material-analysis-section") {
                LabeledContent(tr("学校年度"), JapaneseDateDisplay.schoolYear(analysis.schoolYear))
                LabeledContent(tr("件数"), tr("%lld件", analysis.lessons.size))
                DateRow(tr("最終解析成功"), analysis.parsedAt)
                if (separatePDF) {
                    ActionRow(tr("この解析結果の元PDFを見る"), enabled = operation.ready, onClick = actions.showAnalysisPDF)
                }
                if (source?.digest != record.digest || analysis.version != SpecialScheduleAnalysis.parserVersion) {
                    WarningRow(tr("前回の解析結果です。現在のファイルを解析してください。"))
                }
            }
            sectionHeader(tr("授業一覧"))
            items(analysis.lessons.size) { index ->
                SpecialLessonRow(analysis.lessons[index]) { actions.openLesson(analysis.lessons[index]) }
            }
        }
    }
    if (confirmingRemoval) RemovalConfirmation(state.kind, actions.removeSelection) { confirmingRemoval = false }
}

@Composable
private fun RemovalConfirmation(kind: SpecialScheduleKind, remove: () -> Unit, close: () -> Unit) {
    AlertDialog(
        onDismissRequest = close,
        title = { Text(tr("%@の選択を解除しますか？", kind.title)) },
        text = {
            @Suppress("MaxLineLength")
            Text(tr("端末に保存したこの資料のPDF、解析結果、訂正内容、関連する通知が削除されます。復旧時の退避コピーも、この資料と特定して個別に削除できるものは削除します。OneDriveなどの元ファイルは残ります。"))
        },
        confirmButton = {
            TextButton({ close(); remove() }, Modifier.testTag("special-remove-confirm")) {
                Text(tr("選択を解除"), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(close) { Text(tr("キャンセル")) } },
    )
}

@Composable
private fun SpecialLessonRow(lesson: SpecialScheduleLesson, onClick: () -> Unit) {
    NavigationRow(onClick = onClick) {
        Text(PDFDisplayText.continuous(lesson.subject), style = MaterialTheme.typography.titleMedium)
        Text(
            tr("%@ · %@ · %lld限", JapaneseDateDisplay.full(lesson.date), TimetableDisplayText.className(lesson.className), lesson.period),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        MetadataText(lesson.teacher, lesson.room)
    }
}

@Composable
internal fun SpecialLessonDetail(
    lesson: SpecialScheduleLesson,
    time: String?,
    onBack: () -> Unit,
    positions: ReturnPositionsState? = null,
    diagnose: () -> Unit = {},
    cancel: () -> Unit = {},
) {
    DetailPage(tr("授業詳細"), onBack) {
        section {
            LabeledContent(tr("日付"), JapaneseDateDisplay.full(lesson.date))
            LabeledContent(tr("クラス"), TimetableDisplayText.className(lesson.className))
            LabeledContent(tr("時限"), tr("%lld限", lesson.period))
            if (time != null) LabeledContent(tr("時刻"), TimetableDisplayText.clockRange(time))
            LabeledContent(tr("科目"), PDFDisplayText.continuous(lesson.subject))
            LabeledContent(tr("教員"), writtenOr(lesson.teacher))
            LabeledContent(tr("教室"), writtenOr(lesson.room))
            DisclosureGroup(tr("元のセルの記載")) { SelectableText(lesson.lines.joinToString("\n")) }
        }
        if (positions != null) section(tr("見出し混入の調査")) { ReturnPositionsRows(positions, diagnose, cancel) }
    }
}

/** The state of recording positions for the shown lesson of a return timetable. */
internal data class ReturnPositionsState(
    val operation: OperationState = OperationState(),
    val report: String? = null,
    val message: String? = null,
    val failed: Boolean = false,
)

@Composable
private fun ReturnPositionsRows(state: ReturnPositionsState, diagnose: () -> Unit, cancel: () -> Unit) {
    val context = LocalContext.current
    // Messages of operations started elsewhere do not belong here.
    var requested by rememberSaveable { mutableStateOf(false) }
    var copied by rememberSaveable { mutableStateOf(false) }
    val operation = state.operation
    ActionRow(tr("位置情報を取得"), Modifier.testTag("return-positions-get"), enabled = operation.idle) {
        requested = true
        copied = false
        diagnose()
    }
    if (state.report != null) {
        val label = tr("位置情報をコピー")
        ActionRow(label, Modifier.testTag("return-positions-copy"), enabled = operation.idle) {
            copyPrivately(context, label, state.report)
            copied = true
        }
        if (copied) SecondaryText(tr("位置情報をコピーしました。"))
    }
    if (operation.busy) LoadingRow(tr("位置情報を取得中⋯"), cancel = cancel.takeUnless { operation.cancellationRequested })
    if (requested && state.message != null) {
        if (state.failed) WarningRow(state.message) else SecondaryText(state.message)
    }
}

private fun writtenOr(value: String) = if (value.isEmpty()) tr("記載なし") else PDFDisplayText.continuous(value)
