package jp.n624.takupoke.android.materials

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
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
import java.io.File
import java.io.IOException
import java.nio.file.Files
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.common.writeAtomically
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Source
import jp.n624.takupoke.core.materials.FileServices
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.materials.MaterialsModel
import jp.n624.takupoke.core.materials.ScopedMaterialSelection
import jp.n624.takupoke.core.materials.SpecialSchedulesModel
import jp.n624.takupoke.core.special.SpecialScheduleKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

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
internal class PickedDocuments(private val context: Context, private val scope: CoroutineScope) {
    private class Pick(val period: SchoolDataPeriod, val selection: ScopedMaterialSelection, val restored: Boolean = false) {
        var submitted = false
    }
    private val pending = mutableMapOf<Source, Pick>()
    private val root = File(context.noBackupFilesDir, "PickedDocuments")
    private val disk = Any()
    private var loaded = false

    private fun directory(period: SchoolDataPeriod) = File(root, "${period.schoolYear}-${period.half}")

    /** Before any model or retention cleanup can give back the grant, including in a background worker. */
    fun restore(period: SchoolDataPeriod): Unit = synchronized(disk) {
        val current = directory(period)
        synchronized(this) { pending.entries.removeAll { it.value.period != period } }
        if (!Files.notExists(root.toPath())) {
            val folders = root.listFiles() ?: throw IOException("Could not read pending selections")
            for (folder in folders) {
                if (folder != current && !folder.deleteRecursively()) throw IOException("Could not expire pending selections")
            }
        }
        if (!loaded) {
            for (source in Source.entries) {
                val file = File(current, source.rawValue)
                if (Files.notExists(file.toPath())) continue
                val selection = ScopedMaterialSelection(file.readText())
                synchronized(this) { pending.putIfAbsent(source, Pick(period, selection, restored = true)) }
            }
            loaded = true
        }
    }

    private fun save(source: Source, period: SchoolDataPeriod) {
        scope.launch(Dispatchers.IO) {
            try {
                synchronized(disk) {
                    val pick = synchronized(this@PickedDocuments) { pending[source] }
                    val file = File(directory(period), source.rawValue)
                    if (pick == null || pick.period != period) Files.deleteIfExists(file.toPath())
                    else {
                        Files.createDirectories(directory(period).toPath())
                        file.writeAtomically(pick.selection.url.encodeToByteArray())
                    }
                }
            } catch (error: IOException) {
                Log.w("PickedDocuments", "Could not save pending selection (${error.javaClass.simpleName})")
            }
        }
    }

    @Synchronized fun reserve(source: Source, selection: ScopedMaterialSelection, period: SchoolDataPeriod) {
        if (period != SchoolDataPeriod.current()) return
        // A provider without lasting permissions is reported after the file was read.
        runCatching {
            context.contentResolver.takePersistableUriPermission(Uri.parse(selection.url), Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        pending[source] = Pick(period, selection)
        save(source, period)
    }

    @Synchronized fun addresses() = pending.values.map { it.selection.url }

    @Synchronized fun suspendDelivery() {
        pending.values.forEach { it.submitted = false }
    }

    fun releaseExpired(period: SchoolDataPeriod, files: FileServices) {
        synchronized(this) { pending.entries.removeAll { it.value.period != period } }
        files.provider.releaseGrants(files.reservedGrants)
    }

    /** True when a permission is no longer reserved here. */
    @Synchronized fun deliver(period: SchoolDataPeriod, materials: MaterialsModel, specials: SpecialSchedulesModel): Boolean {
        var finished = false
        for ((source, pick) in pending.toMap()) {
            val regular = materials.state.value
            val special = specials.state.value
            val (ready, model) = when (source) {
                Source.timetable, Source.changes -> regular.ready to materials
                Source.exam, Source.examReturn -> special.ready to specials
            }
            if (pick.period != period || !ready) continue
            val grant = when (source) {
                Source.timetable -> regular.record(MaterialKind.timetable)?.source?.grant
                Source.changes -> regular.record(MaterialKind.changes)?.source?.grant
                Source.exam -> special.sources[SpecialScheduleKind.exam]?.grant
                Source.examReturn -> special.sources[SpecialScheduleKind.examReturn]?.grant
            }
            // The process can end between committing a selection and removing its pending copy.
            val saved = pick.restored && grant?.references(pick.selection) == true
            if (!saved && !pick.submitted) {
                pick.submitted = true
                when (source) {
                    Source.timetable -> materials.selectFile(pick.selection, MaterialKind.timetable)
                    Source.changes -> materials.selectFile(pick.selection, MaterialKind.changes)
                    Source.exam -> specials.importPDF(pick.selection, SpecialScheduleKind.exam)
                    Source.examReturn -> specials.importPDF(pick.selection, SpecialScheduleKind.examReturn)
                }
            }
            // A rejected selection has already ended here and may leave the model's state unchanged.
            if (saved || model.finishedSelection(source)) {
                pending.remove(source)
                save(source, period)
                finished = true
            }
        }
        return finished
    }
}

/** Registered above navigation, since Android may restore the result without restoring the screen that launched it. */
@Composable
internal fun MaterialDocumentPickerHost(
    currentPeriod: () -> SchoolDataPeriod = { SchoolDataPeriod.current() },
    selected: (Source, ScopedMaterialSelection, SchoolDataPeriod) -> Unit,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val deliver by rememberUpdatedState(selected)
    val period by rememberUpdatedState(currentPeriod)
    var pending by rememberSaveable { mutableStateOf<String?>(null) }
    var periodEnd by rememberSaveable { mutableStateOf<Long?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val source = Source.entries.firstOrNull { it.rawValue == pending }
        val current = period()
        pending = null
        if (uri != null && source != null && periodEnd == current.endsAt?.epochSecond) {
            deliver(source, ScopedMaterialSelection(uri.toString()), current)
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
