package jp.n624.takupoke.android.materials

import androidx.compose.foundation.layout.Box
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import jp.n624.takupoke.android.shell.ButtonRow
import jp.n624.takupoke.android.shell.ListRow
import jp.n624.takupoke.android.shell.LocalApplicationData
import jp.n624.takupoke.android.status.StatusLabel
import jp.n624.takupoke.android.status.StatusRow
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.materials.FileCheckRun
import jp.n624.takupoke.core.materials.FileOperationState
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Source
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.materials.MaterialsModel
import jp.n624.takupoke.core.materials.SpecialSchedulesModel
import jp.n624.takupoke.core.materials.presentation
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.status.StatusPresentation

internal data class FileRefreshState(
    /** Each file's state, in the order of the list. */
    val files: List<StatusPresentation>,
    val materials: FileOperationState,
    val specials: FileOperationState,
    /** A file is being read, also when no model operation runs (a retry). */
    val pipelineActive: Boolean = false,
    /** Files that still wait for the end of an earlier job. */
    val recovering: List<Pair<Source, StatusPresentation>> = emptyList(),
    val hasSelection: Boolean = false,
    val run: FileCheckRun? = null,
) {
    val busy: Boolean get() = materials.busy || specials.busy || pipelineActive
    val paused: Boolean get() = materials.automaticChecksSuspended || specials.automaticChecksSuspended
    val summary: StatusPresentation
        get() = StatusPresentation.summary(
            files + listOfNotNull(
                savedDataStatus(materials, "通常時間割・時間割変更の保存データを確認"),
                savedDataStatus(specials, "試験・返却の保存データを確認"),
            ),
            checking = busy,
            paused = paused,
        )

    private fun savedDataStatus(operation: FileOperationState, title: String): StatusPresentation? {
        if (operation.ready) return null
        val tone = if (operation.failed) StatusPresentation.Tone.unavailable else StatusPresentation.Tone.checking
        return StatusPresentation(tr(title), tone)
    }
}

/** The state of all files with the check of all selected ones. */
@Composable
fun FileRefreshControls(materials: MaterialsModel, specials: SpecialSchedulesModel) {
    val data = LocalApplicationData.current
    val center = data.fileCheckCenter
    val regular by materials.state.collectAsState()
    val special by specials.state.collectAsState()
    val observation by data.files.pipeline.observations.collectAsState()
    val checks by center.state.collectAsState()
    // A registration that timed out changes a file's state without a pipeline step.
    materials.fileMonitor.registrations.collectAsState().value
    specials.fileMonitor.registrations.collectAsState().value
    val hasRegular = regular.library.record(MaterialKind.timetable) != null || regular.library.record(MaterialKind.changes) != null
    FileRefreshControls(
        FileRefreshState(
            files = listOf(MaterialKind.timetable, MaterialKind.changes).map { materials.fileStatus(it, observation) } +
                SpecialScheduleKind.entries.map { specials.fileStatus(it, observation) },
            materials = regular.operation,
            specials = special.operation,
            pipelineActive = observation.activeSources.isNotEmpty(),
            recovering = Source.entries.filter(data.files.pipeline::isRecovering)
                .mapNotNull { source -> observation.statuses[source]?.let { source to it.presentation } },
            hasSelection = regular.operation.savedFilesAvailable && hasRegular ||
                special.operation.savedFilesAvailable && special.sources.isNotEmpty(),
            run = checks.selectedFiles,
        ),
        check = { center.checkSelectedFiles() },
        cancel = {
            materials.cancelCurrentOperation()
            specials.cancelCurrentOperation()
            center.cancelRunning()
        },
        resume = {
            materials.resumeAutomaticChecks()
            specials.resumeAutomaticChecks()
        },
    )
}

@Composable
internal fun FileRefreshControls(state: FileRefreshState, check: () -> Unit, cancel: () -> Unit, resume: () -> Unit) {
    ListRow { StatusLabel(state.summary, Modifier.testTag("files-summary")) }
    StatusRow(
        tr("ファイルの自動確認"),
        StatusPresentation.automaticFileChecks(
            state.materials.automaticChecksSuspended,
            state.specials.automaticChecksSuspended,
        ),
        Modifier.testTag("files-automatic-checks"),
    )
    state.recovering.forEach { (source, status) -> StatusRow(source.title, status) }
    ButtonRow(
        tr("選択したファイルの更新を確認"),
        Modifier.testTag("files-check-selected"),
        enabled = !state.busy && state.hasSelection,
        onClick = check,
    )
    if (state.run != null) {
        FileCheckRunView(state.run)
    } else if (!state.busy && (state.materials.lastOperationWasCancelled || state.specials.lastOperationWasCancelled)) {
        ListRow { StatusLabel(StatusPresentation(tr("前回の処理を中止しました"), StatusPresentation.Tone.neutral)) }
    }
    if (state.busy) ButtonRow(tr("処理を中止"), Modifier.testTag("files-cancel"), onClick = cancel)
    if (state.paused) {
        ButtonRow(tr("自動確認を再開"), Modifier.testTag("files-resume"), enabled = !state.busy, onClick = resume)
        ListRow { Caption(tr("自動確認を一時停止しています。次にアプリを開き直すと再開します。")) }
    }
}

/** 「ファイルの操作」 of the title bar. */
@Composable
fun FileRefreshMenu(materials: MaterialsModel, specials: SpecialSchedulesModel) {
    val regular by materials.state.collectAsState()
    val special by specials.state.collectAsState()
    FileRefreshMenu(
        paused = regular.operation.automaticChecksSuspended || special.operation.automaticChecksSuspended,
        busy = regular.operation.busy || special.operation.busy,
        pause = {
            materials.pauseAutomaticChecks()
            specials.pauseAutomaticChecks()
        },
        resume = {
            materials.resumeAutomaticChecks()
            specials.resumeAutomaticChecks()
        },
    )
}

@Composable
internal fun FileRefreshMenu(paused: Boolean, busy: Boolean, pause: () -> Unit, resume: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton({ expanded = true }, Modifier.testTag("file-refresh-menu")) {
            Icon(Icons.Default.MoreVert, tr("ファイルの操作"))
        }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text(tr(if (paused) "自動確認を再開" else "自動確認を一時停止")) },
                enabled = !paused || !busy,
                onClick = {
                    expanded = false
                    if (paused) resume() else pause()
                },
            )
        }
    }
}
