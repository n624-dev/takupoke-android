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
import java.util.UUID
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.common.storageJson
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
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async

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
    private class Pick(val period: SchoolDataPeriod, val selection: ScopedMaterialSelection) {
        var submitted = false
    }
    private val pending = mutableMapOf<Source, Pick>()
    private val root = File(context.noBackupFilesDir, "PickedDocuments")
    val disk = Any()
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
                val text = file.readText()
                val legacy = text.startsWith("content://")
                val selection = if (legacy) ScopedMaterialSelection(text, UUID.randomUUID().toString()) else try {
                    storageJson.decodeFromString(ScopedMaterialSelection.serializer(), text)
                } catch (_: IllegalArgumentException) {
                    // Keep this record intact. Other selections can still be delivered.
                    continue
                }
                val uri = Uri.parse(selection.url)
                if (uri.scheme != "content" || uri.authority.isNullOrBlank()) continue
                // Earlier versions saved just the address. Give it an identity before delivery.
                if (legacy) file.writeSelection(selection)
                synchronized(this) { pending.putIfAbsent(source, Pick(period, selection)) }
            }
            loaded = true
        }
    }

    private fun File.writeSelection(selection: ScopedMaterialSelection) =
        writeAtomically(storageJson.encodeToString(ScopedMaterialSelection.serializer(), selection).encodeToByteArray())

    private fun save(source: Source, period: SchoolDataPeriod) =
        scope.async(Dispatchers.IO) {
            try {
                synchronized(disk) {
                    val pick = synchronized(this@PickedDocuments) { pending[source] }
                    val file = File(directory(period), source.rawValue)
                    if (pick == null || pick.period != period) Files.deleteIfExists(file.toPath())
                    else {
                        Files.createDirectories(directory(period).toPath())
                        file.writeSelection(pick.selection)
                    }
                }
                true
            } catch (error: Exception) {
                Log.w("PickedDocuments", "Could not save pending selection (${error.javaClass.simpleName})")
                false
            }
        }

    @Synchronized fun reserve(source: Source, selection: ScopedMaterialSelection, period: SchoolDataPeriod) {
        if (period != SchoolDataPeriod.current()) return
        // A provider without lasting permissions is reported after the file was read.
        runCatching {
            context.contentResolver.takePersistableUriPermission(Uri.parse(selection.url), Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        pending[source] = Pick(period, selection.copy(requestID = UUID.randomUUID().toString()))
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

    @Synchronized private fun finish(source: Source, pick: Pick, files: FileServices): Deferred<Boolean>? {
        if (!pick.submitted) return null
        if (pending[source] === pick) {
            pending.remove(source)
            files.releaseUnusedGrants()
        }
        // On retry the pick is already out of memory. Save the latest pick, if any, under the same disk lock.
        return save(source, pick.period)
    }

    @Synchronized fun deliver(period: SchoolDataPeriod, materials: MaterialsModel, specials: SpecialSchedulesModel, files: FileServices) {
        for ((source, pick) in pending.toMap()) {
            if (pick.period != period || pick.submitted) continue
            val regular = materials.state.value
            val special = specials.state.value
            val ready = when (source) {
                Source.timetable, Source.changes -> regular.operation.savedFilesAvailable
                Source.exam, Source.examReturn -> special.operation.savedFilesAvailable
            }
            if (!ready) continue
            val grant = when (source) {
                Source.timetable -> regular.record(MaterialKind.timetable)?.source?.grant
                Source.changes -> regular.record(MaterialKind.changes)?.source?.grant
                Source.exam -> special.sources[SpecialScheduleKind.exam]?.grant
                Source.examReturn -> special.sources[SpecialScheduleKind.examReturn]?.grant
            }
            pick.submitted = true
            val finished = { finish(source, pick, files) }
            // The process can end between committing a selection and removing its pending copy.
            if (grant?.requestID != null && grant.requestID == pick.selection.requestID && grant.references(pick.selection)) {
                finished()
                continue
            }
            when (source) {
                Source.timetable -> materials.selectFile(pick.selection, MaterialKind.timetable, finished)
                Source.changes -> materials.selectFile(pick.selection, MaterialKind.changes, finished)
                Source.exam -> specials.importPDF(pick.selection, SpecialScheduleKind.exam, finished)
                Source.examReturn -> specials.importPDF(pick.selection, SpecialScheduleKind.examReturn, finished)
            }
        }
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
