package jp.n624.takupoke.core.materials

import java.time.Instant
import java.util.UUID
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Source
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Step
import jp.n624.takupoke.core.recovery.RecoveryAdoptionResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The state every file operation reports, shown on the file screens. */
data class FileOperationState(
    val ready: Boolean = false,
    val busy: Boolean = false,
    val message: String? = null,
    val failed: Boolean = false,
    val wasPartiallyRecovered: Boolean = false,
    val lastOperationUsedPipeline: Boolean = false,
    val cancellationRequested: Boolean = false,
    val lastOperationWasCancelled: Boolean = false,
    /** The user stopped automatic checks until the app is opened again (iOS: `fileRefreshQueue.suspended`). */
    val automaticChecksSuspended: Boolean = false,
    val pendingUpgrades: Set<Source> = emptySet(),
    /** Explicit stop for this opening, independent of later operations on other files. */
    val upgradesStopped: Boolean = false,
) {
    // Retry remains available even when we can already show the saved results.
    val savedFilesAvailable: Boolean get() = ready || (upgradesStopped && pendingUpgrades.isNotEmpty())
    val widgetReady: Boolean get() = ready && !busy && pendingUpgrades.isEmpty()

    // A cancelled opening offers Retry, but has not established a document failure.
    val documentFailed: Boolean get() = failed && !lastOperationWasCancelled && pendingUpgrades.isEmpty()
    val countdownReady: Boolean get() = ready && Source.changes !in pendingUpgrades && Source.exam !in pendingUpgrades
}

/** The files of one manual check: those started now, and those that wait for an earlier operation first. */
class FileCheckRequest internal constructor(
    val requested: Set<Source>,
    val deferred: Set<Source>,
    internal val checks: Map<Source, FileCheck>,
)

/** One consumer, even when several checks share the same queued read. Main thread only. */
internal class FileCheck(val source: Source) {
    var operation: FileCheckOperation? = null
    var queued = true
}

class FileCheckOperation(val id: UUID, val startedAt: Instant, val selection: Boolean = false) {
    @Volatile
    internal var result: FilePipeline.Status? = null
}

/**
 * The operations both file models have in common. One operation runs at a time; selections and manual checks made
 * meanwhile wait. Use it on [FileServices.main] only.
 */
abstract class SelectedFilesModel<Kind : Any, Worker : Any, Projection : Any> internal constructor(
    protected val files: FileServices,
    queueName: String,
    private val kinds: Map<Kind, Source>,
) {
    protected val queue = OwnerQueue(queueName)
    private val sources = kinds.values.toSet()

    /** Only on [queue]. */
    private var worker: Worker? = null
    private var retired = false
    private var generation = UUID.randomUUID()
    private var control: AcquisitionControl? = null
    private var pendingPipelineRequest: FilePipeline.Request? = null
    // Only upgrades blocked by an active ticket should resume automatically when it exits.
    private var pendingLoad = emptySet<Source>()
    private var pipelineObserver: Job? = null
    private var pipelineObservation: FilePipeline.Observation? = null
    private var projectedCompletions = emptyMap<Source, FilePipeline.Status>()
    private val pipelineMonitorIDs = mutableMapOf<Source, UUID>()
    private val pendingSelections = PendingFileSelections<Kind, ScopedMaterialSelection>()
    private val cancelledSelections = mutableListOf<Pair<SelectionCompletion, Deferred<Boolean>>>()
    private val failedCancellations = mutableListOf<SelectionCompletion>()
    private val pendingManualRefresh = linkedSetOf<Kind>()
    private val checks = mutableListOf<FileCheck>()
    private val selections = mutableMapOf<Source, FileCheckOperation>()
    private val fileRefreshQueue = FileRefreshQueue(files.preferences?.boolean("$queueName.automaticChecksPaused"))

    val fileMonitor: SelectedFileMonitor = SelectedFileMonitor(
        files.scope, files.diagnostics, files.observe, files.waitForRegistration,
        registrationChanged = {
            if (!retired) resumeChecks()
        },
        changed = { id ->
            if (!operation.cancellationRequested && !(operation.upgradesStopped && id in operation.pendingUpgrades)) {
                fileRefreshQueue.request(id)
                runPendingFileRefresh()
            }
        },
    )

    /** The most recently dispatched manual operation per file, for diagnostics. */
    var checkOperations: Map<Source, FileCheckOperation> = emptyMap()
        private set

    /** The operation that is running now, if any. */
    val currentOperationID: UUID? get() = if (operation.busy) control?.operationID else null
    internal val isBusy: Boolean get() = operation.busy
    protected val isRetired: Boolean get() = retired
    protected open val postponedChecks: Set<Source> get() = emptySet()

    protected fun resumeChecks() {
        runPendingSelection()
        runPendingFileRefresh()
    }

    init {
        files.register(this)
    }

    protected abstract var operation: FileOperationState

    /** On [queue]. */
    protected abstract fun open(): Worker

    protected abstract fun load()

    /** On [queue]: everything the screens show, frozen. */
    protected abstract fun project(worker: Worker): Projection
    protected abstract fun outdatedAnalyses(worker: Worker): Map<Source, Kind>
    protected abstract fun wasPartiallyRecovered(worker: Worker): Boolean
    protected abstract fun apply(projection: Projection)
    protected abstract fun clearProjection()

    /** The selected files with their lasting permission, from the current state. */
    protected abstract fun selected(): Map<Kind, SourceGrant?>
    protected abstract fun failureMessage(error: Throwable): String

    /** False when the selection cannot start and is dropped. */
    protected abstract fun startSelection(kind: Kind, selection: ScopedMaterialSelection): Boolean

    /** Reads the original again and analyzes it even when it did not change. */
    abstract fun refresh(kind: Kind)

    protected abstract fun startCheck(requested: Set<Source>)
    protected abstract fun startAutomaticRefresh(requested: Set<Source>)
    protected abstract fun backgroundCheck(): BackgroundCheck<Worker>

    /** All three functions run on [queue]. */
    protected class BackgroundCheck<Worker>(
        val success: String?,
        val load: (Worker, AcquisitionControl) -> Unit,
        val granted: (Worker) -> Set<Source>,
        val refresh: (Worker, Set<Source>, AcquisitionControl) -> Unit,
    )

    protected fun source(kind: Kind): Source = kinds.getValue(kind)

    private fun isBlocked(kind: Kind): Boolean =
        files.pipeline.isRecovering(source(kind)) || fileMonitor.isRegistering(source(kind))

    private fun observePipeline() {
        if (pipelineObserver == null) {
            pipelineObserver = files.scope.launch { files.pipeline.observations.collect { applyPipelineObservation() } }
        }
    }

    private val needsLoad: Boolean
        get() = (!operation.ready && pendingLoad.isEmpty()) || operation.pendingUpgrades.any { it !in pendingLoad }

    fun loadAutomatically() {
        if (!operation.upgradesStopped) loadIfNeeded()
    }

    /** Explicit retry, including when the original provider is no longer available. */
    fun loadIfNeeded() {
        if (operation.busy || retired || !needsLoad) return
        if (operation.upgradesStopped) operation = operation.copy(upgradesStopped = false)
        load()
    }

    internal fun grantsInUse(completed: Map<Source, FilePipeline.Status>): Set<String>? {
        if (!operation.ready || operation.busy || retired || !pendingSelections.isEmpty) return null
        // A retry can commit while the model is idle, before its projection reaches the main thread.
        if (sources.any { completed[it] != null && completed[it] != projectedCompletions[it] }) return null
        return selected().values.mapNotNull { it?.bookmark }.toSet()
    }

    // Selecting and checking

    protected fun select(selection: ScopedMaterialSelection, kind: Kind, finished: SelectionCompletion = { null }) {
        if (retired) return
        files.protectGrant(selection.url)
        // Detach before invalidating even a reservation that has not reached the provider yet.
        val source = source(kind)
        selections.remove(source)
        for (check in checks.filter { it.source == source }) {
            val result = check.operation?.result
            if (result != null && (result.reason != FilePipeline.Reason.selection || result.acquiredThisAttempt)) continue
            check.operation = null
            check.queued = true
        }
        pendingSelections.append(selection, kind, finished)
        files.pipeline.cancel(source)
        runPendingSelection()
    }

    /**
     * Reads a document an earlier version of the app already had permission for. Does nothing when a file of this kind is
     * saved. Until it is, the caller keeps the address and calls this again at the next start.
     */
    fun restoreSelection(kind: Kind, url: String) {
        if (operation.ready && kind !in selected() && url.isNotEmpty()) select(ScopedMaterialSelection(url), kind)
    }

    private fun runPendingSelection() {
        if (retired || operation.busy) return
        // A retry still owns its source after the model becomes idle.
        val active = files.pipeline.activeSources
        selections.keys.retainAll(active)
        checks.removeAll { check ->
            val bound = check.operation ?: return@removeAll false
            if (check.source in active) return@removeAll false
            if (bound.selection && bound.result?.acquiredThisAttempt != true) {
                // The previous document remains. Check it once for all waiting consumers.
                check.operation = null
                check.queued = true
                false
            } else true
        }
        pendingSelections.finishIdle { source(it) in active }
        while (!retired) {
            val (kind, selection) = pendingSelections.take(operation.busy, ::isBlocked) ?: break
            if (startSelection(kind, selection)) return
            pendingSelections.clear(kind)
            files.releaseUnusedGrants()
        }
        if (retired || operation.busy) return
        val refreshed = pendingManualRefresh.firstOrNull { !isBlocked(it) }
        if (refreshed != null) {
            pendingManualRefresh.remove(refreshed)
            refresh(refreshed)
            return
        }
        val waiting = checks.filter { it.queued }
        if (waiting.isEmpty()) return
        val present = if (operation.savedFilesAvailable) selected().keys.map(::source).toSet() else emptySet()
        for (check in waiting) if (check.source !in present) release(check)
        val checked = kinds.keys.firstOrNull { kind ->
            waiting.any { it.queued && it.source == source(kind) } && !blocksCheck(kind)
        } ?: return
        startCheck(setOf(source(checked)))
    }

    /** True when a new download of this file has to wait. It then starts by itself. */
    protected fun defersRefresh(kind: Kind): Boolean {
        if (!operation.busy && !isBlocked(kind)) return false
        pendingManualRefresh.add(kind)
        return true
    }

    /** Null when nothing could start. While another operation runs, the check waits instead of being dropped. */
    fun checkForUpdates(kind: Kind? = null): FileCheckRequest? {
        if (!operation.savedFilesAvailable || retired) return null
        val present = selected().keys
        val wanted = kinds.keys.filter { it in present && (kind == null || it == kind) }
        if (wanted.isEmpty()) return null
        val observation = files.pipeline.observation
        val (deferred, requested) = wanted.partition { operation.busy || blocksCheck(it) }
        val entries = wanted.associate { kind ->
            val source = source(kind)
            val check = FileCheck(source)
            selections[source]?.takeIf { it.result == null }?.let {
                check.operation = it
                check.queued = false
            }
            // Retention can leave an old worker holding the file without a status. It cannot serve this period.
            if (source in observation.activeSources && source !in observation.statuses && kind !in pendingSelections) {
                check.queued = false
            } else checks += check
            source to check
        }
        val started = requested.map(::source).toSet()
        if (started.isNotEmpty()) startCheck(started)
        return FileCheckRequest(started, deferred.map(::source).toSet(), entries)
    }

    private fun blocksCheck(kind: Kind): Boolean =
        isBlocked(kind) || source(kind) in postponedChecks || source(kind) in selections

    /** Bind before the owner queue can reserve a ticket or finish the read. */
    protected fun bindChecks(requested: Set<Source>, selection: Boolean = false) {
        val id = checkNotNull(currentOperationID)
        for (source in requested) {
            val bound = FileCheckOperation(id, Instant.now(), selection)
            files.pipeline.bind(source, bound)
            if (selection) selections[source] = bound else checkOperations = checkOperations + (source to bound)
            for (check in checks.filter { it.source == source && it.queued }) {
                check.operation = bound
                check.queued = false
            }
        }
    }

    /** Release only this consumer. A selection has an owner independent of the check. */
    internal fun release(check: FileCheck, cancelling: Boolean = false) {
        if (!checks.remove(check)) return
        check.queued = false
        val bound = check.operation
        if (bound?.result != null) return
        val id = check.source
        if (cancelling && bound?.selection != true && checks.none { it.source == id }) {
            fileRefreshQueue.discardPending(id)
            pendingManualRefresh.removeAll { source(it) == id }
            fileMonitor.discardPendingRefreshes(id)
            // A deferred check can be waiting behind a retry of an earlier refresh.
            if (bound == null) files.pipeline.cancelRefreshRetry(id)
        }
        if (bound == null) return
        if (bound.selection || checks.any { it.operation === bound }) {
            check.operation = null
            return
        }
        if (!cancelling && files.pipeline.abandonTimedOutRetry(id, bound.id)) return
        if (currentOperationID == bound.id) control?.skip(setOf(check.source))
        files.pipeline.cancelCheck(check.source, bound.id)
    }

    protected fun forgetPending(kind: Kind) {
        pendingSelections.clear(kind)
        pendingManualRefresh.remove(kind)
        for (check in checks.filter { it.source == source(kind) && it.queued }) release(check)
        fileRefreshQueue.discardPending(source(kind))
    }

    private fun runPendingFileRefresh() {
        val requested = fileRefreshQueue.take(
            operation.ready && !retired, operation.busy, files.pipeline.activeSources + fileMonitor.blockedSources + postponedChecks,
        )
        if (requested.isNotEmpty()) startAutomaticRefresh(requested)
    }

    // Following the files while the app is open

    fun setFileMonitoring(foreground: Boolean) {
        if (foreground && retired) return
        fileRefreshQueue.setForeground(foreground)
        fileMonitor.setForeground(foreground)
        publishSuspension()
    }

    fun pauseAutomaticChecks() {
        fileRefreshQueue.suspend()
        fileMonitor.suspend()
        publishSuspension()
    }

    fun resumeAutomaticChecks() {
        if (retired) return
        fileRefreshQueue.resume()
        fileMonitor.resume()
        publishSuspension()
    }

    private fun publishSuspension() {
        operation = operation.copy(automaticChecksSuspended = fileRefreshQueue.suspended)
    }

    private fun updateFileMonitoring(retryFailedFor: Set<Source>) {
        val watched = selected().map { (kind, grant) -> SelectedFileSource(source(kind), grant) }
        fileMonitor.update(watched, retryFailedFor)
    }

    private fun applyPipelineObservation(finishing: Boolean = false) {
        if (retired || operation.busy) return
        val current = files.pipeline.observation.restricting(sources)
        if (pendingLoad.any { it !in current.activeSources }) {
            pendingLoad = emptySet()
            loadAutomatically()
            return
        }
        val previous = pipelineObservation
        if (!finishing && current == previous) return
        pipelineObservation = current
        if (current.completed != previous?.completed && current.completed != projectedCompletions) {
            reloadPipelineProjection()
        } else if (!finishing && current.activeSources.isEmpty() && previous?.activeSources?.isNotEmpty() == true) {
            // Retention cleared the old ticket's status, so its exit has no completion to project.
            files.releaseUnusedGrants()
        }
        resumeChecks()
    }

    /** A retried job finishes without a running operation, so its result is read again here. */
    private fun reloadPipelineProjection() {
        if (!operation.ready || retired) return
        val captured = generation
        val pending = operation.pendingUpgrades
        queue.async {
            val outcomes = files.pipeline.observation.restricting(sources).completed
            val projection = worker?.let(::project)
            val waiting = remainingUpgrades(pending)
            if (projection != null) files.post {
                if (!retired && generation == captured) {
                    apply(projection)
                    if (waiting != pending) {
                        pendingLoad = pendingLoad intersect waiting
                        operation = operation.copy(
                            pendingUpgrades = waiting, upgradesStopped = operation.upgradesStopped && waiting.isNotEmpty(),
                        )
                    }
                    projectedCompletions = outcomes
                    updateFileMonitoring(claimMonitorRegistrations(outcomes))
                    applyPipelineResult(files.pipeline.observation)
                    files.releaseUnusedGrants()
                }
            }
        }
    }

    private fun claimMonitorRegistrations(outcomes: Map<Source, FilePipeline.Status>): Set<Source> {
        val latest = files.pipeline.observation.completed
        val current = outcomes.filter { (source, status) -> latest[source]?.id == status.id }
        return FilePipeline.claimMonitorRegistrations(current, pipelineMonitorIDs)
    }

    private fun applyPipelineResult(observation: FilePipeline.Observation) {
        val request = pendingPipelineRequest
        if (operation.busy || request == null) return
        val result = observation.result(request.id, request.sources) ?: return
        pendingPipelineRequest = null
        operation = when (result) {
            FilePipeline.RequestResult.Succeeded -> operation.copy(message = request.successMessage)
            FilePipeline.RequestResult.Cancelled ->
                operation.copy(lastOperationWasCancelled = true, message = MaterialError.Code.cancelled.localizedDescription)
            is FilePipeline.RequestResult.Failed -> operation.copy(failed = true, message = result.message)
        }
    }

    // Running one operation

    private fun remainingUpgrades(pending: Set<Source>): Set<Source> {
        val current = worker ?: return pending
        return if (pending.isEmpty()) pending else pending intersect outdatedAnalyses(current).keys
    }

    protected fun perform(
        success: String?,
        completion: ((Boolean) -> Unit)? = null,
        succeeded: (Projection) -> Unit = {},
        onStart: () -> Unit = {},
        work: (Worker, AcquisitionControl) -> Unit,
    ) {
        if (operation.busy || retired) {
            completion?.invoke(false)
            return
        }
        val opening = !operation.ready
        val pending = operation.pendingUpgrades
        operation = operation.copy(
            busy = true, cancellationRequested = false, lastOperationWasCancelled = false, failed = false, message = null,
            lastOperationUsedPipeline = false, automaticChecksSuspended = fileRefreshQueue.suspended,
        )
        val captured = generation
        val control = AcquisitionControl(files.provider, files.pipeline.intentSnapshot, files.currentPeriod())
        this.control = control
        onStart()
        pendingPipelineRequest = null
        // Jobs and their retries can finish after foreground monitoring stops.
        observePipeline()
        queue.async {
            val result = runCatching { work(worker ?: open().also { worker = it }, control) }
            val interrupted = result.exceptionOrNull()?.let(FileOperationOutcome::isCancellation) == true
            val projection = worker?.let { value -> runCatching { project(value) }.getOrNull() }
            val deferred = control.deferredUpgrades?.takeUnless { interrupted }
            // Cancellation can precede upgradeStored or stop its loop before later files are visited.
            val remaining = when {
                projection == null -> pending
                opening && interrupted -> remainingUpgrades(sources)
                else -> remainingUpgrades(pending)
            }
            val recovered = worker?.let(::wasPartiallyRecovered) == true
            val outcomes = files.pipeline.observation
            files.scope.launch {
                val cancellationSaved = awaitCancelledSelections(captured)
                if (retired || generation != captured) {
                    completion?.invoke(false)
                } else {
                    // A system interruption leaves the opening to the next activation.
                    val resumeOpening = opening && interrupted && !operation.upgradesStopped
                    val waiting = if (resumeOpening) pending else remaining + deferred.orEmpty()
                    if (projection != null && !resumeOpening) {
                        apply(projection)
                        projectedCompletions = outcomes.completed.filterKeys { it in sources }
                    }
                    val blocked = deferred ?: (pendingLoad intersect waiting)
                    pendingLoad = if (operation.cancellationRequested) emptySet() else blocked
                    // Keep Retry available when every file is blocked or the opening was interrupted.
                    val ready = projection != null && !(opening && interrupted) &&
                        (blocked.isEmpty() || selected().keys.any { source(it) !in blocked })
                    operation = operation.copy(
                        ready = ready, wasPartiallyRecovered = recovered, pendingUpgrades = waiting,
                        upgradesStopped = operation.upgradesStopped && (!ready || waiting.isNotEmpty()),
                    )
                    val error = result.exceptionOrNull()
                        ?: FilePipeline.Failure.cancelled.takeIf { operation.cancellationRequested && !ready }
                    val end = Finished(success, control, outcomes, error, projection, cancellationSaved)
                    finish(end, completion, succeeded)
                }
            }
        }
    }

    private class Finished<Projection>(
        val success: String?,
        val control: AcquisitionControl,
        val outcomes: FilePipeline.Observation,
        val error: Throwable?,
        val projection: Projection?,
        val cancellationSaved: Boolean,
    )

    private fun finish(end: Finished<Projection>, completion: ((Boolean) -> Unit)?, succeeded: (Projection) -> Unit) {
        val requestID = end.control.operationID
        val pipelineSources = end.control.pipelineSources
        val stillRunning = pipelineSources.any {
            end.outcomes.statuses[it]?.requestID == requestID && it in end.outcomes.activeSources
        }
        control = null
        val cancelled = operation.cancellationRequested
        operation = operation.copy(busy = false, cancellationRequested = false, lastOperationUsedPipeline = end.control.usedPipeline)
        if (cancelled) {
            fileRefreshQueue.discardPending()
            fileMonitor.discardPendingRefreshes()
        }
        val own = end.outcomes.restricting(pipelineSources).completed.filterValues { it.requestID == requestID }
        updateFileMonitoring(claimMonitorRegistrations(own) + (end.control.acquiredProviderSources - pipelineSources))
        if (stillRunning && !cancelled && completion == null) {
            // A retry follows. Its result arrives through the pipeline.
            pendingPipelineRequest = FilePipeline.Request(requestID, pipelineSources, end.success)
            applyPipelineResult(files.pipeline.observation)
        } else {
            report(end, cancelled, succeeded)
            completion?.invoke(end.error == null)
        }
        applyPipelineObservation(finishing = true)
        files.releaseUnusedGrants()
    }

    private fun report(end: Finished<Projection>, cancelled: Boolean, succeeded: (Projection) -> Unit) {
        val error = end.error
        if (!end.cancellationSaved) {
            if (error == null && end.projection != null) succeeded(end.projection)
            return reportCancellationFailure()
        }
        if (error == null) {
            operation = operation.copy(message = end.success)
            if (end.projection != null) succeeded(end.projection)
            return
        }
        val stopped = FileOperationOutcome.isCancellation(error)
        val message = if (stopped) MaterialError.Code.cancelled.localizedDescription else failureMessage(error)
        // Foreground activation retries its own interruption. An explicit stop needs a retry action.
        val retryOpening = cancelled && !operation.ready
        operation = operation.copy(lastOperationWasCancelled = stopped, failed = !stopped || retryOpening, message = message)
    }

    // Another pick can be cancelled while an earlier removal is still being saved.
    private suspend fun awaitCancelledSelections(captured: UUID): Boolean {
        if (cancelledSelections.isEmpty()) return true
        while (generation == captured && cancelledSelections.isNotEmpty()) {
            // A reopened model must still see the removal if retention interrupts this wait.
            val (finish, removal) = cancelledSelections.first()
            val saved = try {
                removal.await()
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                false
            }
            if (generation != captured) return false
            cancelledSelections.removeAt(0)
            if (!saved) failedCancellations += finish
        }
        return failedCancellations.isEmpty()
    }

    private fun reportCancellationFailure() {
        operation = operation.copy(
            busy = false, cancellationRequested = false, lastOperationWasCancelled = false, failed = true,
            lastOperationUsedPipeline = false, message = tr("ファイル選択の中止を保存できませんでした。次回起動時に再び読み込まれることがあります。"),
        )
    }

    /** @param userInitiated false when the app stops the work itself, because of a period change. */
    fun cancelCurrentOperation(userInitiated: Boolean = true) {
        val hadPendingChecks = checks.isNotEmpty()
        checks.forEach {
            it.queued = false
            if (it.operation?.selection == true && it.operation?.result?.acquiredThisAttempt != true) it.operation = null
        }
        checks.clear()
        selections.clear()
        // Even an idle model can have a provider query, a debounce or a blocked automatic check.
        fileRefreshQueue.discardPending()
        fileMonitor.discardPendingRefreshes()
        val busy = operation.busy
        if (!busy && !hadPendingChecks && pendingManualRefresh.isEmpty() && pendingLoad.isEmpty() &&
            pendingSelections.isEmpty && failedCancellations.isEmpty() &&
            cancelledSelections.isEmpty() && sources.none(files.pipeline::isRecovering)
        ) return
        files.diagnostics.record(Step.cancelled)
        if (userInitiated && (!operation.ready || operation.pendingUpgrades.isNotEmpty())) {
            operation = operation.copy(upgradesStopped = true)
        }
        pendingLoad = emptySet()
        if (!retired) {
            val removals = failedCancellations + pendingSelections.clearAll()
            failedCancellations.clear()
            for (finish in removals) finish()?.let { cancelledSelections += finish to it }
        }
        pendingManualRefresh.clear()
        control?.cancel()
        files.pipeline.cancel(*sources.toTypedArray())
        if (busy || cancelledSelections.isNotEmpty()) {
            operation = operation.copy(
                busy = true, cancellationRequested = true, lastOperationWasCancelled = false, failed = false,
                message = tr("中止を要求しました。処理の終了を待っています。"),
            )
        }
        if (!busy && !retired) {
            pendingPipelineRequest = null
            val captured = generation
            files.scope.launch(start = CoroutineStart.UNDISPATCHED) {
                val saved = awaitCancelledSelections(captured)
                if (retired || generation != captured) return@launch
                if (!saved) reportCancellationFailure()
                else operation = operation.copy(
                    busy = false, cancellationRequested = false, lastOperationWasCancelled = true, failed = !operation.ready,
                    message = MaterialError.Code.cancelled.localizedDescription,
                )
                applyPipelineObservation(finishing = true)
                files.releaseUnusedGrants()
            }
        }
        files.checksCancelled(sources, userInitiated)
    }

    // Background checks and retention

    /** False when nothing was checked or a check failed. Cancelling the caller stops the work and waits for its end. */
    suspend fun refreshInBackground(): Boolean = withContext(files.main) {
        if (fileRefreshQueue.suspended || operation.busy || retired) return@withContext false
        if (needsLoad && !operation.upgradesStopped) {
            performAndWait(success = null, work = backgroundCheck().load)
            if (operation.upgradesStopped || operation.lastOperationWasCancelled) return@withContext false
        }
        if (!operation.ready || fileRefreshQueue.suspended || operation.busy || retired) return@withContext false
        val check = backgroundCheck()
        val blocked = fileMonitor.blockedSources + operation.pendingUpgrades + postponedChecks
        performAndWait(check.success) { worker, control -> check.refresh(worker, check.granted(worker) - blocked, control) }
    }

    /** On the main thread. */
    protected suspend fun performAndWait(success: String?, work: (Worker, AcquisitionControl) -> Unit): Boolean {
        val finished = CompletableDeferred<Boolean>()
        val started = !operation.busy && !retired
        perform(success, completion = { finished.complete(it) }) { worker, control ->
            control.check()
            work(worker, control)
        }
        val own = control.takeIf { started }
        try {
            return finished.await()
        } catch (error: CancellationException) {
            own?.cancel()
            withContext(NonCancellable) { finished.await() }
            throw error
        }
    }

    /** Saves a result the user accepted. The outcome says whether trying again can help. */
    protected suspend fun adopt(verify: (Worker, () -> Unit) -> Unit, save: (Worker) -> Unit): RecoveryAdoptionResult =
        withContext(files.main) {
            var failed = false
            val saved = performAndWait(tr("復旧結果を採用しました。")) { worker, control ->
                verify(worker, control::check)
                control.check()
                try {
                    save(worker)
                } catch (error: Exception) {
                    failed = true
                    throw error
                }
            }
            when {
                saved -> RecoveryAdoptionResult.saved
                failed -> RecoveryAdoptionResult.retryableFailure
                else -> RecoveryAdoptionResult.invalidated
            }
        }

    /** Closes the saved files, so that those of the old period can be deleted. */
    suspend fun closeForRetention() {
        withContext(files.main) {
            retired = true
            pendingLoad = emptySet()
            pipelineObserver?.cancel()
            pipelineObserver = null
            pipelineObservation = null
            projectedCompletions = emptyMap()
            val all = sources.toTypedArray()
            files.pipeline.cancel(*all)
            files.pipeline.clearStatuses(*all)
            generation = UUID.randomUUID()
            setFileMonitoring(false)
            pendingSelections.clearAll()
            pendingManualRefresh.clear()
            cancelCurrentOperation(userInitiated = false)
            val closed = CompletableDeferred<Unit>()
            queue.async {
                worker = null
                closed.complete(Unit)
            }
            withContext(NonCancellable) { closed.await() }
            control = null
            pendingPipelineRequest = null
            checkOperations = emptyMap()
            clearProjection()
            operation = FileOperationState(automaticChecksSuspended = fileRefreshQueue.suspended)
            fileMonitor.update(emptyList())
        }
    }

    fun resumeAfterRetention() {
        retired = false
    }
}
