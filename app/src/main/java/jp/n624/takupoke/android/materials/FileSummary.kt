package jp.n624.takupoke.android.materials

import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.materials.FilePipeline
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Source
import jp.n624.takupoke.core.materials.FileStatusPresentation
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.materials.MaterialsModel
import jp.n624.takupoke.core.materials.SelectedFilesModel
import jp.n624.takupoke.core.materials.SpecialSchedulesModel
import jp.n624.takupoke.core.materials.excludedChangeRows
import jp.n624.takupoke.core.materials.presentation
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.status.StatusPresentation

/** A running check comes before the saved state. Its success is already part of the saved state. */
private fun SelectedFilesModel<*, *, *>.liveStatus(source: Source, observation: FilePipeline.Observation): StatusPresentation? {
    fileMonitor.timeoutStatus(source)?.let { return it }
    val running = observation.statuses[source] ?: return null
    return running.presentation.takeIf { running.stage != FilePipeline.Stage.succeeded && running.stage != FilePipeline.Stage.unchanged }
}

/** The state of a file for lists and its detail. Screens also observe the monitor's registrations. */
fun MaterialsModel.fileStatus(kind: MaterialKind, observation: FilePipeline.Observation): StatusPresentation {
    val source = Source.entries.first { it.rawValue == kind.rawValue }
    liveStatus(source, observation)?.let { return it }
    val state = state.value
    val year = automaticChangeSchoolYear
    val status = FileStatusPresentation.material(
        state.library, kind, year, recoveryRejected = kind in state.rejectedRecoveryKinds,
    ).status
    val excludedCount = if (kind == MaterialKind.changes) state.library.excludedChangeRows(year).size else 0
    if (excludedCount == 0) return status
    val excluded = tr("%lld行を除外して読み込んでいます。", excludedCount)
    return status.copy(detail = status.detail?.let { "$it\n$excluded" } ?: excluded)
}

fun SpecialSchedulesModel.fileStatus(kind: SpecialScheduleKind, observation: FilePipeline.Observation): StatusPresentation {
    val source = Source.entries.first { it.rawValue == kind.rawValue }
    liveStatus(source, observation)?.let { return it }
    val state = state.value
    return FileStatusPresentation.special(
        state.availability, kind, recoveryRejected = kind in state.rejectedRecoveryKinds,
    ).status
}
