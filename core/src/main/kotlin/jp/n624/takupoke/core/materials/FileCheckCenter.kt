package jp.n624.takupoke.core.materials

import java.time.Duration
import java.time.Instant
import java.util.UUID
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Source
import jp.n624.takupoke.core.special.SpecialScheduleKind
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The latest run of each scope. */
data class FileCheckCenterState(
    val selectedFiles: FileCheckRun? = null,
    /** The files of the status screen's check. */
    val statusFiles: FileCheckRun? = null,
    val singleFiles: Map<Source, FileCheckRun> = emptyMap(),
) {
    internal val allRuns: List<FileCheckRun> get() = listOfNotNull(selectedFiles, statusFiles) + singleFiles.values

    internal fun mapUnfinished(transform: (FileCheckRun) -> FileCheckRun): FileCheckCenterState {
        fun next(run: FileCheckRun) = if (run.isFinished) run else transform(run)
        return FileCheckCenterState(selectedFiles?.let(::next), statusFiles?.let(::next), singleFiles.mapValues { next(it.value) })
    }
}

/** Keeps the manual file checks, so that their progress and results stay after leaving a screen. Nothing is saved. */
class FileCheckCenter(
    private val files: FileServices,
    private val materials: MaterialsModel,
    private val specials: SpecialSchedulesModel,
    private val now: () -> Instant = Instant::now,
) {
    @Suppress("EnumEntryName")
    enum class Scope { selectedFiles, statusCheck }

    private data class Stall(val since: Instant, val completed: Int)

    private val mutableState = MutableStateFlow(FileCheckCenterState())
    val state: StateFlow<FileCheckCenterState> = mutableState.asStateFlow()
    private val userCancelled = mutableSetOf<UUID>()
    private val bindings = mutableMapOf<UUID, Map<Source, FileCheck>>()
    private val stalls = mutableMapOf<UUID, Stall>()
    private var watcher: Job? = null
    private val runs: List<FileCheckRun> get() = mutableState.value.allRuns

    init {
        files.onChecksCancelled(::noteCancelled)
    }

    /** Checks every selected file. Null when nothing could start. */
    fun checkSelectedFiles(scope: Scope = Scope.selectedFiles): UUID? {
        val started = now()
        val run = newRun(listOfNotNull(materials.checkForUpdates(), specials.checkForUpdates()), started) ?: return null
        mutableState.update { if (scope == Scope.statusCheck) it.copy(statusFiles = run) else it.copy(selectedFiles = run) }
        begin()
        return run.id
    }

    fun check(source: Source) {
        val started = now()
        val request = when (source) {
            Source.timetable -> materials.checkForUpdates(MaterialKind.timetable)
            Source.changes -> materials.checkForUpdates(MaterialKind.changes)
            Source.exam -> specials.checkForUpdates(SpecialScheduleKind.exam)
            Source.examReturn -> specials.checkForUpdates(SpecialScheduleKind.examReturn)
        }
        val run = newRun(listOfNotNull(request), started) ?: return
        mutableState.update { it.copy(singleFiles = it.singleFiles + (source to run)) }
        begin()
    }

    private fun newRun(requests: List<FileCheckRequest>, started: Instant): FileCheckRun? {
        if (requests.isEmpty()) return null
        val deferred = requests.flatMap { it.deferred }.toSet()
        val wanted = requests.flatMap { it.requested }.toSet() + deferred
        return FileCheckRun(sources = Source.entries.filter { it in wanted }, deferred = deferred, startedAt = started).also { run ->
            bindings[run.id] = requests.flatMap { it.checks.entries }.associate { it.toPair() }
        }
    }

    fun run(id: UUID?): FileCheckRun? = runs.firstOrNull { it.id == id }
    fun isRunning(id: UUID?): Boolean = run(id)?.isFinished == false
    fun wasCancelledByUser(id: UUID?): Boolean = id in userCancelled

    private fun operations(id: UUID) = bindings.getValue(id).mapNotNull { (source, check) ->
        check.operation?.let { source to it }
    }.toMap()

    private fun release(checks: Collection<FileCheck>, cancelling: Boolean = false) {
        for (check in checks) {
            materials.release(check, cancelling)
            specials.release(check, cancelling)
        }
    }

    fun cancelRunning() = stop(runs)

    /** Stops only this run. */
    fun cancel(id: UUID?) = stop(listOfNotNull(run(id)))

    private fun stop(stopped: List<FileCheckRun>) {
        val open = stopped.filter { !it.isFinished }.map { it.id }
        userCancelled += open
        for (id in open) release(bindings.getValue(id).values, cancelling = true)
        refresh(open.toSet())
    }

    private fun noteCancelled(sources: Set<Source>, userInitiated: Boolean) {
        if (userInitiated) {
            userCancelled += runs.filter { run -> !run.isFinished && run.sources.any { it in sources && !run.outcome(it).isFinished } }
                .map { it.id }
        }
        refresh(cancelledSources = sources)
    }

    /**
     * Returns when the run has an answer for every file or was replaced. Without [honoringCancellation] it keeps
     * waiting after the caller was cancelled, up to [limit].
     */
    suspend fun waitUntilFinished(id: UUID, honoringCancellation: Boolean = true, limit: Duration? = null) {
        val deadline = limit?.let { now() + it }
        while (isRunning(id) && (deadline == null || now() < deadline)) {
            if (honoringCancellation) delay(INTERVAL) else withContext(NonCancellable) { delay(INTERVAL) }
        }
    }

    /** The models finish after their pipeline jobs, so open runs are read again at a short interval. */
    private fun begin() {
        refresh()
        if (watcher?.isActive == true) return
        watcher = files.scope.launch {
            while (runs.any { !it.isFinished }) {
                delay(INTERVAL)
                refresh()
            }
        }
    }

    internal fun refresh() = refresh(emptySet())

    private fun refresh(stopping: Set<UUID> = emptySet(), cancelledSources: Set<Source> = emptySet()) {
        val state = mutableState.value
        val observation = files.pipeline.observation
        val idle = !materials.isBusy && !specials.isBusy
        mutableState.value = state.mapUnfinished { old ->
            val checks = bindings.getValue(old.id)
            val cancelled = old.id in stopping
            val bound = old.adopt(operations(old.id))
            val current = if (cancelledSources.isEmpty()) bound else bound.cancel(cancelledSources, now())
            val at = now()
            val updated = current.update(observation.statuses, cancelled, at, singleFile = old in state.singleFiles.values)
            val run = expireWorkerWaits(updated, checks, observation, at)
            if (run.isFinished) return@mapUnfinished run
            val pending = checks.values.filter { !run.outcome(it.source).isFinished }
            val stalled = idle && pending.none {
                it.source in observation.activeSources && it.operation?.id != null &&
                    observation.statuses[it.source]?.requestID == it.operation?.id
            }
            if (stalled && (pending.none { it.queued || it.operation?.selection == true } || waitedTooLong(run))) {
                run.finishRemaining(now())
            } else run
        }
        val open = runs.filter { !it.isFinished }
        // Includes expired requests and runs superseded in the same scope.
        val ids = open.map { it.id }.toSet()
        for (id in bindings.keys - ids) release(bindings.remove(id).orEmpty().values)
        for (run in open) if (stalls[run.id]?.completed != run.completedCount) stalls[run.id] = Stall(now(), run.completedCount)
        stalls.keys.retainAll(ids)
    }

    /** A worker can outlive its ticket's time budget. Each consumer has its own deadline, even in a busy model. */
    private fun expireWorkerWaits(
        run: FileCheckRun, checks: Map<Source, FileCheck>, observation: FilePipeline.Observation, at: Instant,
    ): FileCheckRun {
        if (run.isFinished || Duration.between(run.startedAt, at) <= PENDING_LIMIT) return run
        val expired = checks.filter { (source, check) ->
            val status = observation.statuses[source] ?: return@filter false
            !run.outcome(source).isFinished && source in observation.activeSources &&
                status.stage == FilePipeline.Stage.timedOut && status.waitingForWorker &&
                (check.queued || check.operation?.id == status.requestID)
        }
        if (expired.isEmpty()) return run
        // Detach now so a returning worker cannot dispatch a queued read while other files are still running.
        release(expired.values)
        val outcomes = run.outcomes + expired.keys.associateWith { FileCheckRun.Outcome.TimedOut }
        return run.copy(
            requests = run.requests - expired.keys, outcomes = outcomes,
            finishedAt = at.takeIf { outcomes.values.all { it.isFinished } },
        )
    }

    /** Counted from the last time a file of the run finished: a queue that never moves must not keep it open. */
    private fun waitedTooLong(run: FileCheckRun): Boolean {
        val stall = stalls[run.id]?.takeIf { it.completed == run.completedCount } ?: return false
        return Duration.between(stall.since, now()) > PENDING_LIMIT
    }

    private companion object {
        const val INTERVAL = 300L
        val PENDING_LIMIT: Duration = Duration.ofSeconds(300)
    }
}

/** Files whose change monitoring could not start. */
object FileMonitorProblems {
    fun failed(registrations: Map<Source, SelectedFileMonitor.Registration>): List<Source> = Source.entries.filter {
        registrations[it] == SelectedFileMonitor.Registration.failed || registrations[it] == SelectedFileMonitor.Registration.timedOut
    }
}
