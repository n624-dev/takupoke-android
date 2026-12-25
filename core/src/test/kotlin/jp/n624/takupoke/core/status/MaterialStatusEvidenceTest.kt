package jp.n624.takupoke.core.status

import java.time.Instant
import java.util.UUID
import jp.n624.takupoke.core.materials.FileOperationState
import jp.n624.takupoke.core.materials.FilePipeline
import jp.n624.takupoke.core.materials.FilePipeline.Stage
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Source
import jp.n624.takupoke.core.materials.FileStatusPresentation
import jp.n624.takupoke.core.materials.MaterialsModelState
import jp.n624.takupoke.core.materials.SpecialSchedulesModelState
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.timetable.TimetableDaySchedule.RequiredDocument
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MaterialStatusEvidenceTest {
    private val ready = FileOperationState(ready = true)
    private val materials = MaterialsModelState(operation = ready)
    private val specials = SpecialSchedulesModelState(operation = ready)

    private fun status(stage: Stage) = FilePipeline.Status(
        UUID.randomUUID(), UUID.randomUUID(), FilePipeline.Reason.manual, stage, startedAt = Instant.EPOCH,
    )

    private fun states(evidence: FileStatusEvidence) = evidence.updates.map { it.state }

    @Test
    fun aRunningOrFailedOperationDecidesBeforeTheSavedState() {
        val saved = FileStatusPresentation(StatusPresentation("", StatusPresentation.Tone.good), true, DataUpdateState.confirmed)
        val unsaved = saved.copy(hasSavedAnalysis = false, updateState = DataUpdateState.unused)
        for (stage in Stage.entries) {
            val expected = when (stage) {
                Stage.succeeded, Stage.unchanged, Stage.cancelled -> DataUpdateState.confirmed to DataUpdateState.unused
                Stage.failed, Stage.timedOut, Stage.recovering -> DataUpdateState.failed to DataUpdateState.unavailable
                else -> DataUpdateState.checking to DataUpdateState.checking
            }
            val status = status(stage)
            assertEquals(
                expected, MaterialStatusEvidence.applying(status, saved) to MaterialStatusEvidence.applying(status, unsaved), stage.name,
            )
        }
    }

    @Test
    fun missingDocumentsAreUnavailableAndUnreadyModelsHaveOneItem() {
        val none = MaterialStatusEvidence.make(materials, specials, 2032, emptyMap(), emptySet())
        assertTrue(none.ready)
        assertEquals(List(4) { DataUpdateState.unused }, states(none))

        val missing = setOf(RequiredDocument.Timetable, RequiredDocument.Special(SpecialScheduleKind.examReturn))
        val required = MaterialStatusEvidence.make(materials, specials, 2032, mapOf(Source.exam to status(Stage.parsing)), missing)
        assertEquals(
            listOf(DataUpdateState.unavailable, DataUpdateState.unused, DataUpdateState.checking, DataUpdateState.unavailable),
            states(required),
        )

        val broken = MaterialsModelState(operation = FileOperationState(failed = true))
        val evidence = MaterialStatusEvidence.make(broken, SpecialSchedulesModelState(), 2032, emptyMap(), emptySet())
        assertFalse(evidence.ready)
        assertTrue(evidence.failed)
        assertEquals(listOf(DataUpdateState.unavailable, DataUpdateState.checking), states(evidence))
    }
}
