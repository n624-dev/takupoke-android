package jp.n624.takupoke.core.materials

import java.io.File
import jp.n624.takupoke.core.common.PreferenceStore
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Source
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * What the two file models share. Construct one, then both models with it.
 *
 * @param root a private directory that is not backed up. Uses its subdirectories in [privatePaths].
 * @param main the single thread on which the models are used and publish their state.
 */
class FileServices(
    val root: File,
    val provider: SelectedFileProviding,
    val analyzer: MaterialPDFAnalyzer,
    val observe: SelectedFileObservationFactory,
    val main: CoroutineDispatcher = Dispatchers.Main.immediate,
    val currentPeriod: () -> SchoolDataPeriod = { SchoolDataPeriod.current() },
    limits: FilePipeline.Limits = FilePipeline.Limits(),
    val waitForRegistration: suspend (Source) -> Unit = { delay(30_000) },
    internal val preferences: PreferenceStore? = null,
) {
    val scope = CoroutineScope(SupervisorJob() + main)
    val diagnostics = FileRefreshDiagnostics()
    val pipeline = FilePipeline(limits, diagnostics, currentPeriod)
    val workspace = PipelineWorkspace(File(root, JOBS))

    /** Documents whose permission must be kept although no saved file uses it yet. */
    var reservedGrants: () -> Set<String> = { emptySet() }

    private val models = mutableListOf<SelectedFilesModel<*, *, *>>()
    private val cancellationListeners = mutableListOf<(Set<Source>, Boolean) -> Unit>()

    /** The Boolean says whether the user, not a period change, stopped the checks. */
    fun onChecksCancelled(listener: (Set<Source>, Boolean) -> Unit) {
        cancellationListeners += listener
    }

    internal fun checksCancelled(sources: Set<Source>, userInitiated: Boolean) =
        cancellationListeners.forEach { it(sources, userInitiated) }

    internal fun register(model: SelectedFilesModel<*, *, *>) {
        models += model
    }

    internal fun post(work: () -> Unit) {
        scope.launch { work() }
    }

    /** Only while everything saved is known and nothing runs, so that no permission in use is given back. */
    internal fun releaseUnusedGrants() {
        val current = pipeline.observation
        if (models.size < 2 || current.activeSources.isNotEmpty()) return
        val used = models.map { it.grantsInUse(current.completed) ?: return }.flatten().toSet() + reservedGrants()
        runCatching { provider.releaseGrants(used) }
    }

    companion object {
        internal const val JOBS = "SchoolFileJobs"
        internal const val MATERIALS = "SchoolMaterials"
        internal const val SPECIALS = "SpecialSchedules"
        val privatePaths = listOf(JOBS, MATERIALS, SPECIALS)
    }
}
