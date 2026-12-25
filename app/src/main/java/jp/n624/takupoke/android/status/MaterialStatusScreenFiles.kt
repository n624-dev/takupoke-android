package jp.n624.takupoke.android.status

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.UUID
import jp.n624.takupoke.android.shell.ApplicationData
import jp.n624.takupoke.core.common.SchoolDate
import jp.n624.takupoke.core.materials.FileCheckCenter
import jp.n624.takupoke.core.materials.FileCheckRun
import jp.n624.takupoke.core.materials.FileServices
import jp.n624.takupoke.core.materials.MaterialsModel
import jp.n624.takupoke.core.materials.SpecialSchedulesModel
import jp.n624.takupoke.core.status.FileStatusEvidence
import jp.n624.takupoke.core.status.MaterialStatusEvidence
import jp.n624.takupoke.core.status.MaterialStatusFileChecks
import jp.n624.takupoke.core.status.StatusFileChecks

/** The status screens' view of the timetable file models. [progress] shows a run, [screen] is the Timetable Files screen. */
class MaterialStatusScreenFiles(
    private val application: ApplicationData,
    private val services: FileServices,
    private val materials: MaterialsModel,
    private val specials: SpecialSchedulesModel,
    private val center: FileCheckCenter,
    private val progress: @Composable (FileCheckRun) -> Unit,
    override val screen: @Composable () -> Unit,
) : StatusScreenFiles, StatusFileChecks by MaterialStatusFileChecks(center, materials, specials, services.pipeline) {
    @Composable
    override fun evidence(): FileStatusEvidence {
        val materialState by materials.state.collectAsStateWithLifecycle()
        val specialState by specials.state.collectAsStateWithLifecycle()
        val observation by services.pipeline.observations.collectAsStateWithLifecycle()
        val events by application.schoolEvents.state.collectAsStateWithLifecycle()
        val state by application.state.collectAsStateWithLifecycle()
        val classValue by application.preferences.timetableSelectedClasses.flow.collectAsStateWithLifecycle()
        val today = SchoolDate.today()
        val readyForPeriod = state.readyForCurrentPeriod
        val missing = remember(
            materialState.scheduleGeneration, materialState.ready, specialState.scheduleGeneration, specialState.ready,
            events.analysis, classValue, readyForPeriod, today,
        ) {
            val classes = if (readyForPeriod) classValue.split('|').filter { it.isNotEmpty() } else emptyList()
            MaterialStatusEvidence.missingDocuments(materialState, specialState, events.analysis, classes, today)
        }
        return MaterialStatusEvidence.make(
            materialState, specialState, materials.automaticChangeSchoolYear, observation.statuses, missing,
        )
    }

    @Composable
    override fun Progress(run: UUID) {
        val state by center.state.collectAsStateWithLifecycle()
        state.statusFiles?.takeIf { it.id == run }?.let { progress(it) }
    }

    override fun diagnosticsReport(): String = services.diagnostics.report
}
