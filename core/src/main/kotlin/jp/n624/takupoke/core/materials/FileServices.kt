package jp.n624.takupoke.core.materials

import java.io.File
import java.util.concurrent.ConcurrentHashMap
import jp.n624.takupoke.core.common.PreferenceStore
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Source
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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

    /** Also read on IO while releasing permissions. */
    @Volatile var reservedGrants: () -> Set<String> = { emptySet() }

    private val models = mutableListOf<SelectedFilesModel<*, *, *>>()
    private val cancellationListeners = mutableListOf<(Set<Source>, Boolean) -> Unit>()
    private var protectedGrants: MutableSet<String>? = null
    private var cleanupPending = false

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

    /** A pick can leave the reservations and reach either model during a sweep. */
    internal fun protectGrant(url: String) {
        protectedGrants?.add(url)
    }

    /** Start only when both models have applied all committed selections. */
    internal fun releaseUnusedGrants() {
        if (protectedGrants != null) {
            cleanupPending = true
            return
        }
        val current = pipeline.observation
        if (models.size < 2 || current.activeSources.isNotEmpty()) return
        val used = ConcurrentHashMap.newKeySet<String>()
        for (model in models) used.addAll(model.grantsInUse(current.completed) ?: return)
        protectedGrants = used
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    runCatching { provider.releaseGrants { reservedGrants() + used } }
                }
            } finally {
                protectedGrants = null
                if (cleanupPending) {
                    cleanupPending = false
                    releaseUnusedGrants()
                }
            }
        }
    }

    companion object {
        internal const val JOBS = "SchoolFileJobs"
        internal const val MATERIALS = "SchoolMaterials"
        internal const val SPECIALS = "SpecialSchedules"
        val privatePaths = listOf(JOBS, MATERIALS, SPECIALS)
    }
}
