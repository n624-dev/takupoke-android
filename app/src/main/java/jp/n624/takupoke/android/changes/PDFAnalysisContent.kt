package jp.n624.takupoke.android.changes

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import jp.n624.takupoke.android.shell.LabeledContent
import jp.n624.takupoke.android.shell.PickerRow
import jp.n624.takupoke.android.status.StatusRow
import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.materials.MaterialLibraryState
import jp.n624.takupoke.core.pdf.PDFAnalysis
import jp.n624.takupoke.core.pdf.PDFDisplayText
import jp.n624.takupoke.core.pdf.PDFLesson
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.recovery.RecoveryJobState
import jp.n624.takupoke.core.special.TimetableDisplayText
import jp.n624.takupoke.core.status.StatusPresentation

internal data class PDFAnalysisState(
    val library: MaterialLibraryState,
    val status: StatusPresentation,
    val operation: OperationState = OperationState(),
    /** A failure of this run that is not stored with the file. */
    val failure: PDFParseError? = null,
    val hasSelectedPDF: Boolean = false,
    val hasAnalysisPDF: Boolean = false,
    val selectedClass: String = "",
    /** Monday = 1; 0 shows every day. */
    val selectedWeekday: Int = 0,
)

internal class PDFAnalysisActions(
    val analyze: () -> Unit = {},
    val refresh: () -> Unit = {},
    val chooseFile: () -> Unit = {},
    val cancel: () -> Unit = {},
    val showSelectedPDF: () -> Unit = {},
    val showAnalysisPDF: () -> Unit = {},
    val openLesson: (PDFLesson) -> Unit = {},
    val selectClass: (String) -> Unit = {},
    val selectWeekday: (Int) -> Unit = {},
    /** null when recovery on this device is not available. */
    val recover: (() -> Unit)? = null,
)

/** The regular timetable's file, its analysis and the lessons that were read. */
@Composable
internal fun PDFAnalysisContent(state: PDFAnalysisState, actions: PDFAnalysisActions, parts: FileCheckParts, onBack: () -> Unit) {
    val kind = MaterialKind.timetable
    val source = state.library.record(kind)
    val analysis = state.library.pdfAnalyses[kind.rawValue]
    val parseAttempt = state.library.pdfParseAttempts[kind.rawValue]
    val attempt = state.library.attempts[kind.rawValue]
    val operation = state.operation
    val canRead = operation.idle && source != null
    // The shown analysis may belong to an earlier file than the selected one.
    val separatePDF = state.hasAnalysisPDF && (!state.hasSelectedPDF || analysis?.sourceDigest != source?.digest)
    val lessons = analysis?.lessons.orEmpty().filter {
        (state.selectedClass.isEmpty() || it.className == state.selectedClass) &&
            (state.selectedWeekday == 0 || it.weekday == state.selectedWeekday)
    }
    DetailPage(kind.title, onBack, actions = { AnalyzeButton(canRead, actions.analyze) }) {
        section(tr("状態"), "material-state-section") {
            if (source != null) {
                StatusRow(source.originalName, state.status.omittingRepeatedDetail(attempt?.userFailure), modifier = rowModifier)
            }
            OperationRows(operation, actions.cancel)
            if (operation.lastOperationWasCancelled) SecondaryText(tr("前回の処理を中止しました。"))
            AttemptFailureRow(attempt)
            (state.failure ?: parseAttempt?.failure)?.let { PDFAnalysisFailureRows(it, hasPreviousAnalysis = analysis != null) }
        }
        val job = parseAttempt?.recoveryJob
        if (job != null && job.pdfHash == source?.digest && job.state == RecoveryJobState.pending) {
            section(tr("復旧")) { RecoveryRows(actions.recover, operation.busy) }
        }
        if (source != null) {
            fileInformation(source.byteCount, source.lastAcquiredAt ?: source.acquiredAt, source.lastCheckedAt, source.sourceModifiedAt, parts)
        }
        section(tr("操作"), "material-actions-section") {
            parts.check(!canRead)
            ActionRow(tr("同じファイルを再取得"), enabled = canRead, onClick = actions.refresh)
            ActionRow(
                tr(if (separatePDF) "選択中のPDFを見る" else "保存済みのPDFを見る"),
                Modifier.testTag("material-show-pdf"),
                enabled = operation.ready && state.hasSelectedPDF,
                onClick = actions.showSelectedPDF,
            )
            ActionRow(
                tr("ファイルを選び直す"),
                enabled = operation.idle,
                accessibilityLabel = tr("%@のファイルを選び直す", kind.title),
                onClick = actions.chooseFile,
            )
        }
        if (analysis == null) {
            section { SecondaryText(tr("解析結果がありません。")) }
        } else {
            section(tr("解析結果"), "material-analysis-section") {
                TimetableAnalysisRows(analysis, source?.digest)
                if (separatePDF) {
                    ActionRow(tr("この解析結果の元PDFを見る"), enabled = operation.ready, onClick = actions.showAnalysisPDF)
                }
            }
            section(tr("絞り込み")) { LessonFilters(analysis, state, actions) }
            items(lessons.size) { index -> LessonRow(lessons[index]) { actions.openLesson(lessons[index]) } }
        }
    }
}

@Composable
internal fun RecoveryRows(recover: (() -> Unit)?, busy: Boolean) {
    WarningRow(tr("新しい資料は未反映です。"))
    if (recover != null) ActionRow(tr("端末内で復旧する"), enabled = !busy, onClick = recover)
}

@Composable
private fun TimetableAnalysisRows(analysis: PDFAnalysis, currentDigest: String?) {
    BodyText(analysis.sourceName)
    LabeledContent(tr("学校年度"), JapaneseDateDisplay.schoolYear(analysis.schoolYear))
    analysis.term?.let { LabeledContent(tr("学期"), it) }
    DateRow(tr("最終解析成功"), analysis.parsedAt)
    LabeledContent(tr("件数"), tr("%lld件", analysis.lessons.size + analysis.events.size))
    val outdated = analysis.sourceDigest != currentDigest || analysis.version != PDFAnalysis.currentVersion(MaterialKind.timetable)
    if (analysis.version < 3) {
        WarningRow(tr("旧版の解析結果には文字順の誤りが含まれる場合があります。保存済みPDFを再解析してください。"))
    } else if (outdated) {
        WarningRow(tr("前回の解析結果です。現在のファイルを解析してください。"))
    }
}

@Composable
private fun LessonFilters(analysis: PDFAnalysis, state: PDFAnalysisState, actions: PDFAnalysisActions) {
    val classes = analysis.lessons.map { it.className }.distinct().sorted()
    ClassFilter(classes, state.selectedClass, TimetableDisplayText::className, actions.selectClass)
    PickerRow(
        tr("曜日"),
        (0..5).toList(),
        state.selectedWeekday,
        label = { if (it == 0) tr("すべて") else pdfWeekday(it) },
        modifier = Modifier.testTag("material-weekday-filter"),
        onSelect = actions.selectWeekday,
    )
}

@Composable
private fun LessonRow(lesson: PDFLesson, onClick: () -> Unit) {
    NavigationRow(onClick = onClick) {
        Text(PDFDisplayText.continuous(lesson.names.cellSubject), style = MaterialTheme.typography.titleMedium)
        Text(
            tr("%@ · %@曜 · %lld限", TimetableDisplayText.className(lesson.className), pdfWeekday(lesson.weekday), lesson.period),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        MetadataText(lesson.names.cellTeacher, lesson.names.cellRoom)
    }
}

@Composable
internal fun MetadataText(teacher: String, room: String) {
    val metadata = listOf(teacher, room).filter { it.isNotEmpty() }
    if (metadata.isNotEmpty()) Text(PDFDisplayText.continuous(metadata.joinToString(" / ")), style = MaterialTheme.typography.bodySmall)
}
