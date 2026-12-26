package jp.n624.takupoke.android.materials

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Source
import jp.n624.takupoke.core.materials.FileServices
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.materials.MaterialsModel
import jp.n624.takupoke.core.materials.ScopedMaterialSelection
import jp.n624.takupoke.core.materials.SpecialSchedulesModel
import jp.n624.takupoke.core.special.SpecialScheduleKind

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

internal val LocalMaterialDocumentPicker = staticCompositionLocalOf<(FileSelectionRequest) -> Unit> {
    error("No document picker")
}

/** A result may arrive before the saved files open. Retention releases permissions on an IO thread. */
internal class PickedDocuments(private val context: Context) {
    private class Pick(val period: SchoolDataPeriod, val selection: ScopedMaterialSelection)
    private val pending = mutableMapOf<Source, Pick>()

    @Synchronized fun reserve(source: Source, selection: ScopedMaterialSelection) {
        val pick = Pick(SchoolDataPeriod.current(), selection)
        // A provider without lasting permissions is reported after the file was read.
        runCatching {
            context.contentResolver.takePersistableUriPermission(Uri.parse(selection.url), Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        pending[source] = pick
    }

    @Synchronized fun addresses() = pending.values.map { it.selection.url }

    fun releaseExpired(period: SchoolDataPeriod, files: FileServices) {
        synchronized(this) { pending.entries.removeAll { it.value.period != period } }
        files.provider.releaseGrants(files.reservedGrants)
    }

    @Synchronized fun deliver(period: SchoolDataPeriod, materials: MaterialsModel, specials: SpecialSchedulesModel) {
        for ((source, pick) in pending.toMap()) {
            val ready = when (source) {
                Source.timetable, Source.changes -> materials.state.value.ready
                Source.exam, Source.examReturn -> specials.state.value.ready
            }
            if (pick.period == period && !ready) continue
            pending.remove(source)
            if (pick.period != period) continue
            when (source) {
                Source.timetable -> materials.selectFile(pick.selection, MaterialKind.timetable)
                Source.changes -> materials.selectFile(pick.selection, MaterialKind.changes)
                Source.exam -> specials.importPDF(pick.selection, SpecialScheduleKind.exam)
                Source.examReturn -> specials.importPDF(pick.selection, SpecialScheduleKind.examReturn)
            }
        }
    }
}

/** Registered above navigation, since Android may restore the result without restoring the screen that launched it. */
@Composable
internal fun MaterialDocumentPickerHost(
    currentPeriod: () -> SchoolDataPeriod = { SchoolDataPeriod.current() },
    selected: (Source, ScopedMaterialSelection) -> Unit,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val deliver by rememberUpdatedState(selected)
    val period by rememberUpdatedState(currentPeriod)
    var pending by rememberSaveable { mutableStateOf<String?>(null) }
    var periodEnd by rememberSaveable { mutableStateOf<Long?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val source = Source.entries.firstOrNull { it.rawValue == pending }
        pending = null
        if (uri != null && source != null && periodEnd == period().endsAt?.epochSecond) {
            deliver(source, ScopedMaterialSelection(uri.toString()))
        }
    }
    val choose: (FileSelectionRequest) -> Unit = remember(launcher, context) {
        { request ->
            // A second tap before the picker appears must not open another one.
            if (pending == null) {
                pending = request.source.rawValue
                periodEnd = period().endsAt?.epochSecond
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
    CompositionLocalProvider(LocalMaterialDocumentPicker provides choose, content = content)
}
