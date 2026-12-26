package jp.n624.takupoke.core.status

import java.time.Duration
import java.time.LocalDate
import java.util.UUID
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.materials.FileCheckCenter
import jp.n624.takupoke.core.materials.FilePipeline
import jp.n624.takupoke.core.materials.FilePipeline.Stage
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Source
import jp.n624.takupoke.core.materials.FileStatusPresentation
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.materials.MaterialsModelState
import jp.n624.takupoke.core.materials.SpecialSchedulesModelState
import jp.n624.takupoke.core.pdf.PDFAnalysis
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.status.StatusPresentation.Tone
import jp.n624.takupoke.core.timetable.TimetableDaySchedule
import jp.n624.takupoke.core.timetable.TimetableDaySchedule.RequiredDocument
import jp.n624.takupoke.core.timetable.TimetableSchedule

/** The status check's own run of the timetable files, in the center's `statusCheck` scope. */
class MaterialStatusFileChecks(
    private val center: FileCheckCenter,
) : StatusFileChecks {
    override fun start(): UUID? = center.checkSelectedFiles(FileCheckCenter.Scope.statusCheck)

    /** With a [limit] it also waits after a cancel. */
    override suspend fun waitUntilFinished(run: UUID, limit: Duration?) =
        center.waitUntilFinished(run, honoringCancellation = limit == null, limit = limit)

    override fun result(run: UUID): StatusFileChecks.Result? {
        val finished = center.run(run) ?: return null
        return finished.resultMessage?.let { StatusFileChecks.Result(it, finished.resultTone == Tone.attention) }
    }

    override fun wasCancelledByUser(run: UUID): Boolean = center.wasCancelledByUser(run)

    override fun cancel(run: UUID) = center.cancel(run)
}

/** What the saved files and the running checks say about each kind of timetable file. */
object MaterialStatusEvidence {
    fun make(
        materials: MaterialsModelState, specials: SpecialSchedulesModelState, changeSchoolYear: Int?,
        statuses: Map<Source, FilePipeline.Status>, missing: Set<RequiredDocument>,
    ) = FileStatusEvidence(
        ready = materials.ready && specials.ready,
        failed = !materials.ready && materials.failed || !specials.ready && specials.failed,
        updates = materialUpdates(materials, changeSchoolYear, statuses, missing) + specialUpdates(specials, statuses, missing),
    )

    private fun materialUpdates(
        state: MaterialsModelState, year: Int?, statuses: Map<Source, FilePipeline.Status>, missing: Set<RequiredDocument>,
    ): List<DataStatusItem> {
        if (!state.ready) return listOf(notReady(tr("通常時間割・時間割変更"), state.failed))
        return listOf(MaterialKind.timetable to Source.timetable, MaterialKind.changes to Source.changes).map { (kind, source) ->
            if (kind == MaterialKind.timetable && RequiredDocument.Timetable in missing) {
                return@map DataStatusItem(kind.title, DataUpdateState.unavailable)
            }
            val file = FileStatusPresentation.material(state.library, kind, year, kind in state.rejectedRecoveryKinds)
            DataStatusItem(kind.title, applying(statuses[source], file))
        }
    }

    private fun specialUpdates(
        state: SpecialSchedulesModelState, statuses: Map<Source, FilePipeline.Status>, missing: Set<RequiredDocument>,
    ): List<DataStatusItem> {
        if (!state.ready) return listOf(notReady(tr("試験・返却時間割"), state.failed))
        return SpecialScheduleKind.entries.map { kind ->
            if (RequiredDocument.Special(kind) in missing) return@map DataStatusItem(kind.title, DataUpdateState.unavailable)
            val source = if (kind == SpecialScheduleKind.exam) Source.exam else Source.examReturn
            val file = FileStatusPresentation.special(state.availability, kind, kind in state.rejectedRecoveryKinds)
            DataStatusItem(kind.title, applying(statuses[source], file))
        }
    }

    private fun notReady(title: String, failed: Boolean) =
        DataStatusItem(title, if (failed) DataUpdateState.unavailable else DataUpdateState.checking)

    /** The latest operation on the file decides while it runs and when it failed. */
    internal fun applying(status: FilePipeline.Status?, file: FileStatusPresentation): DataUpdateState = when (status?.stage) {
        null, Stage.succeeded, Stage.unchanged, Stage.cancelled -> file.updateState
        Stage.failed, Stage.timedOut, Stage.recovering ->
            if (file.hasSavedAnalysis) DataUpdateState.failed else DataUpdateState.unavailable
        Stage.queued, Stage.access, Stage.acquiring, Stage.checkingDigest, Stage.parsing, Stage.validating, Stage.saving ->
            DataUpdateState.checking
    }

    /** The documents that the selected classes need on [day] and that are not usable. */
    fun missingDocuments(
        materials: MaterialsModelState, specials: SpecialSchedulesModelState, events: PDFAnalysis?, classes: List<String>, day: LocalDate,
    ): Set<RequiredDocument> {
        if (!materials.ready || !specials.ready || classes.isEmpty()) return emptySet()
        val schedule = TimetableDaySchedule(
            materials.library.pdfAnalyses[MaterialKind.timetable.rawValue], materials.library.changeAnalysis, events,
            specials.scheduleAnalyses, includesChanges = true,
            sourceIndex = TimetableSchedule.SourceIndex(materials.scheduleMaterials, events, specials.scheduleAnalyses),
        )
        return classes.flatMap { name -> schedule.missingDocuments(day, name).map { it.document } }.toSet()
    }
}
