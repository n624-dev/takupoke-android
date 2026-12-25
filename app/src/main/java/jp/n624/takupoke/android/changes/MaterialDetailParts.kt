package jp.n624.takupoke.android.changes

import android.text.format.Formatter
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import jp.n624.takupoke.android.pdf.SavedPDFView
import jp.n624.takupoke.android.shell.InlineWarning
import jp.n624.takupoke.android.shell.LabeledContent
import jp.n624.takupoke.android.shell.ListRow
import jp.n624.takupoke.android.shell.LoadingRow
import jp.n624.takupoke.android.shell.PickerRow
import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.materials.AcquisitionAttempt
import jp.n624.takupoke.core.materials.SavedPDFLease
import jp.n624.takupoke.core.pdf.PDFParseError
import java.io.File
import java.time.DayOfWeek
import java.time.Instant
import java.time.format.TextStyle

/** The running operation of the model behind a file's detail screen. */
internal data class OperationState(
    val ready: Boolean = true,
    val busy: Boolean = false,
    val cancellationRequested: Boolean = false,
    val lastOperationWasCancelled: Boolean = false,
) {
    val idle: Boolean get() = ready && !busy
}

/** The parts of a file's detail screen that observe the shared file checks themselves. */
internal class FileCheckParts(
    val latestAttempt: @Composable () -> Unit = {},
    val monitorWarning: @Composable () -> Unit = {},
    val check: @Composable (disabled: Boolean) -> Unit = {},
)

@Composable
internal fun OperationRows(operation: OperationState, cancel: () -> Unit) {
    if (!operation.busy) return
    LoadingRow(
        tr(if (operation.cancellationRequested) "中止して処理の終了を待っています⋯" else "ファイルを処理中⋯"),
        cancel = cancel.takeUnless { operation.cancellationRequested },
    )
}

@Composable
internal fun WarningRow(message: String, modifier: Modifier = Modifier) = ListRow { InlineWarning(message, modifier) }

@Composable
internal fun AttemptFailureRow(attempt: AcquisitionAttempt?) {
    val failure = attempt?.userFailure ?: return
    if (attempt.wasCancelled) SecondaryText(failure) else WarningRow(failure)
}

@Composable
internal fun AnalyzeButton(enabled: Boolean, onClick: () -> Unit) {
    Button(onClick, Modifier.testTag("material-analyze"), enabled = enabled) { Text(tr("解析する")) }
}

@Composable
internal fun DateRow(title: String, date: Instant?) {
    if (date != null) LabeledContent(title, JapaneseDateDisplay.dateTime(date))
}

internal fun LazyListScope.fileInformation(
    byteCount: Int,
    acquiredAt: Instant,
    lastCheckedAt: Instant?,
    sourceModifiedAt: Instant?,
    parts: FileCheckParts,
    notice: String? = null,
) = section(tr("ファイル情報"), "material-file-section") {
    if (notice != null) WarningRow(notice)
    LabeledContent(tr("サイズ"), Formatter.formatFileSize(LocalContext.current, byteCount.toLong()))
    DateRow(tr("最終取得"), acquiredAt)
    DateRow(tr("最終確認成功"), lastCheckedAt)
    parts.latestAttempt()
    parts.monitorWarning()
    DateRow(tr("元ファイルの更新"), sourceModifiedAt)
}

@Composable
internal fun PDFAnalysisFailureRows(failure: PDFParseError, hasPreviousAnalysis: Boolean) {
    val tag = Modifier.testTag("pdf-failure-message")
    if (failure.code == PDFParseError.Code.cancelled) SecondaryText(failure.userMessage, tag) else WarningRow(failure.userMessage, tag)
    if (hasPreviousAnalysis) SecondaryText(failure.retentionMessage)
    failure.userCode?.let { LabeledContent(tr("エラーコード"), it, Modifier.testTag("pdf-failure-code")) }
}

/** The class choice of a list. A saved choice that the file no longer has stays selected and is explained. */
@Composable
internal fun ClassFilter(classes: List<String>, selected: String, className: (String) -> String, onSelect: (String) -> Unit) {
    val missing = selected.isNotEmpty() && selected !in classes
    PickerRow(
        tr("クラス"),
        listOfNotNull("", selected.takeIf { missing }) + classes,
        selected,
        label = {
            when {
                it.isEmpty() -> tr("すべて")
                missing && it == selected -> tr("%@（保存済み・現在のファイルに該当なし）", className(it))
                else -> className(it)
            }
        },
        modifier = Modifier.testTag("material-class-filter"),
        onSelect = onSelect,
    )
    if (missing) WarningRow(tr("選択したクラスは現在の解析結果にありません。選択は保持しています。"))
}

/** Whether the saved original can be opened now. */
internal fun canOpenPDF(file: File?): Boolean = file?.let(SavedPDFLease::open)?.also { it.close() } != null

/** Holds the original until the viewer closes, also when a newer file replaces it meanwhile. */
@Composable
internal fun LeasedPDFView(file: File, title: String, dismiss: () -> Unit) {
    val lease = remember(file) { SavedPDFLease.open(file) }
    DisposableEffect(lease) { onDispose { lease?.close() } }
    SavedPDFView(lease?.url ?: file, title, dismiss)
}

@Composable
internal fun PDFOpenFailure(onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(tr("保存したPDFを開けませんでした")) },
        text = { Text(tr("時間割ファイルを再取得するか、選び直してください。")) },
        confirmButton = { TextButton(onClose) { Text(tr("閉じる")) } },
    )
}

/** PDF weekday numbers are Monday = 1 through Friday = 5. */
internal fun pdfWeekday(weekday: Int): String =
    if (weekday in 1..5) DayOfWeek.of(weekday).getDisplayName(TextStyle.SHORT, JapaneseDateDisplay.locale) else ""
