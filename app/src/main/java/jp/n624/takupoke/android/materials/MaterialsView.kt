package jp.n624.takupoke.android.materials

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import jp.n624.takupoke.android.events.SchoolEventsSettingsView
import jp.n624.takupoke.android.settings.UsageHelpTopic
import jp.n624.takupoke.android.settings.UsageHelpTopicView
import jp.n624.takupoke.android.shell.InlineWarning
import jp.n624.takupoke.android.shell.ListRow
import jp.n624.takupoke.android.shell.LocalApplicationData
import jp.n624.takupoke.android.shell.LocalNavigator
import jp.n624.takupoke.android.shell.NavigationRow
import jp.n624.takupoke.android.shell.openMaterial
import jp.n624.takupoke.android.shell.openSpecial
import jp.n624.takupoke.core.changes.ChangeNormalizer
import jp.n624.takupoke.core.common.SchoolDate
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.materials.FileOperationState
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.materials.source
import jp.n624.takupoke.core.special.SpecialScheduleKind

/** School events come from the server on Android. */
private val regularKinds = listOf(MaterialKind.timetable, MaterialKind.changes)

/** The four files of the timetable, their checks and the way to their details. */
@Composable
fun MaterialsView(setupMode: Boolean = false) {
    val data = LocalApplicationData.current
    val navigator = LocalNavigator.current
    val materials = data.materials
    val specials = data.specialSchedules
    val regular by materials.state.collectAsState()
    val special by specials.state.collectAsState()
    val year by data.preferences.changeDefaultSchoolYear.flow.collectAsState()
    val validYear = ChangeNormalizer.effectiveSchoolYear(year, SchoolDate.today()) != null
    val observation by data.files.pipeline.observations.collectAsState()
    LaunchedEffect(data) {
        materials.loadAutomatically()
        specials.loadAutomatically()
        data.schoolEvents.loadIfNeeded()
    }
    val choose = LocalMaterialDocumentPicker.current
    val files = regularKinds.map { kind ->
        val record = regular.record(kind)
        MaterialFile(
            kind.source, materials.fileStatus(kind, observation), isSelected = record != null, name = record?.originalName,
            canSelect = regular.operation.savedFilesAvailable && !regular.busy && (kind != MaterialKind.changes || validYear),
        )
    } + SpecialScheduleKind.entries.map { kind ->
        val source = special.sources[kind]
        MaterialFile(
            kind.source, specials.fileStatus(kind, observation),
            // A saved result stays reachable after its file was removed.
            isSelected = source != null || kind in special.records,
            name = source?.originalName ?: special.records[kind]?.originalName,
            canSelect = special.operation.savedFilesAvailable && !special.busy,
        )
    }
    MaterialsContent(
        MaterialsState(
            files, regular.operation.saved(), special.operation.saved(),
            regular.wasPartiallyRecovered || special.wasPartiallyRecovered, setupMode,
        ),
        MaterialsActions(
            chooseFile = { choose(FileSelectionRequest(it)) },
            openFile = { source ->
                regularKinds.firstOrNull { it.source == source }?.let(navigator::openMaterial)
                SpecialScheduleKind.entries.firstOrNull { it.source == source }?.let(navigator::openSpecial)
            },
            reloadMaterials = materials::loadIfNeeded,
            reloadSpecials = specials::loadIfNeeded,
            openOneDriveHelp = { navigator.push("materials/help") { UsageHelpTopicView(UsageHelpTopic.gettingStarted) } },
            openSchoolEvents = { navigator.push("materials/events") { SchoolEventsSettingsView(data.schoolEvents) } },
        ),
        menu = { FileRefreshMenu(materials, specials) },
        refreshControls = {
            FileRefreshControls(materials, specials)
            FileMonitorWarning(rememberFailedFileMonitors(materials, specials))
            if (!validYear && regular.record(MaterialKind.changes) == null) {
                NavigationRow(tr("西暦1900〜9998の学校年度を入力してください。")) { navigator.openMaterial(MaterialKind.changes) }
            }
            files.filter { !it.isSelected && data.needsReselection(it.source) }.forEach {
                ListRow { InlineWarning(tr("以前のファイルの場所を読み取れませんでした。%@を選び直してください。", it.source.title)) }
            }
        },
    )
}

private fun FileOperationState.saved() = SavedFilesState(ready, busy, message, failed && !lastOperationUsedPipeline)
