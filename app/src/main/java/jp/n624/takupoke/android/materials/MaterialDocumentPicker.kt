package jp.n624.takupoke.android.materials

import android.content.ActivityNotFoundException
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Source
import jp.n624.takupoke.core.materials.ScopedMaterialSelection

/** What the user is asked to pick for one of the four files. */
data class FileSelectionRequest(val source: Source) {
    val mimeType: String
        get() = when (source) {
            Source.changes -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            else -> "application/pdf"
        }
    val instruction: String
        get() = when (source) {
            Source.changes -> tr("時間割変更のExcelファイルを選んでください")
            Source.timetable -> tr("通常時間割のPDFを選んでください")
            else -> tr("%@のPDFを選んでください", source.title)
        }
}

/**
 * Opens the system's file picker. [selected] gets the picked document. Closing the picker without a choice changes nothing.
 */
@Composable
fun rememberMaterialDocumentPicker(selected: (Source, ScopedMaterialSelection) -> Unit): (FileSelectionRequest) -> Unit {
    val context = LocalContext.current
    val deliver by rememberUpdatedState(selected)
    // The system may end the app while the picker is open, so the request survives a restart.
    var pending by rememberSaveable { mutableStateOf<String?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val source = Source.entries.firstOrNull { it.rawValue == pending }
        pending = null
        if (uri != null && source != null) {
            // At once, because reading may wait behind another operation. A provider without lasting
            // permissions is reported after the file was read.
            runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            deliver(source, ScopedMaterialSelection(uri.toString()))
        }
    }
    return remember(launcher, context) {
        { request ->
            // A second tap before the picker appears must not open another one.
            if (pending == null) {
                pending = request.source.rawValue
                try {
                    launcher.launch(arrayOf(request.mimeType))
                    // The picker has no place for our text, so it is shown over it for a moment.
                    Toast.makeText(context, request.instruction, Toast.LENGTH_LONG).show()
                } catch (_: ActivityNotFoundException) {
                    pending = null
                    Toast.makeText(context, tr("ファイルの選択画面を開けませんでした。"), Toast.LENGTH_LONG).show()
                }
            }
        }
    }
}
