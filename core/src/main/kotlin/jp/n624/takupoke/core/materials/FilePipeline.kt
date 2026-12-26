package jp.n624.takupoke.core.materials

import java.time.Instant
import java.util.UUID
import java.util.concurrent.Future
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Source
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable

/**
 * Runs one job per file. Provider and parser jobs never receive the live store, and an expired job
 * keeps its private workspace until its blocking work has really returned.
 */
class FilePipeline(
    val limits: Limits = Limits(),
    private val diagnostics: FileRefreshDiagnostics = FileRefreshDiagnostics(),
    private val currentPeriod: () -> SchoolDataPeriod = { SchoolDataPeriod.current() },
    private val now: () -> Double = ::uptimeSeconds,
) {
    @Suppress("EnumEntryName")
    @Serializable
    enum class Stage {
        queued, access, acquiring, checkingDigest, parsing, validating, saving, succeeded, unchanged, cancelled, timedOut, failed, recovering
    }

    @Suppress("EnumEntryName")
    @Serializable
    enum class Reason { automatic, manual, selection, background, review }

    sealed interface RequestResult {
        data object Succeeded : RequestResult
        data object Cancelled : RequestResult
        data class Failed(val message: String) : RequestResult
    }

    data class Request(val id: UUID, val sources: Set<Source>, val successMessage: String?)

    /** Shared instances without a stack trace: compare them with `===`. */
    class Failure private constructor(private val key: String) : Exception(key, null, false, false) {
        val localizedDescription: String get() = tr(key)

        companion object {
            val cancelled = Failure("確認を中止しました。")
            val timedOut = Failure("更新確認が期限切れになりました。")
            val recovering = Failure("旧処理の終了を待っています。終了後に再取得できます。")
            val stale = Failure("資料または保存期間が変わったため、この結果は反映しませんでした。")
        }
    }

    /** Seconds. */
    data class Limits(
        val access: Double = 30.0,
        val idle: Double = 60.0,
        val parsing: Double = 120.0,
        val overall: Double = 240.0,
        val retryDelay: Double = 3.0,
        val retries: Int = 2,
    )

    data class Status(
        val id: UUID,
        val requestID: UUID,
        val reason: Reason,
        val stage: Stage,
        val waitingForWorker: Boolean = false,
        val attempt: Int = 0,
        val startedAt: Instant,
        val finishedAt: Instant? = null,
        val requestFinishedAt: Instant? = null,
        val requestResult: RequestResult? = null,
        val checkedAt: Instant? = null,
        val acquiredThisAttempt: Boolean = false,
        /** The file's content matched the saved one; analysis may still have been redone. */
        val sameContent: Boolean = false,
        val acquiredAt: Instant? = null,
        val parsedAt: Instant? = null,
        val acquisitionProblem: AcquisitionProblem? = null,
        val attemptedAcquisition: Boolean = false,
    ) {
        /** A saved acquisition is usable for monitoring even when parsing it failed afterwards. */
        val canRetryMonitorRegistration: Boolean
            get() = acquiredThisAttempt && requestFinishedAt != null &&
                (stage == Stage.succeeded || stage == Stage.unchanged || stage == Stage.failed)
    }

    data class Observation(
        val statuses: Map<Source, Status> = emptyMap(),
        val activeSources: Set<Source> = emptySet(),
        val completed: Map<Source, Status> = emptyMap(),
        val providerAttempts: Map<Source, Status> = emptyMap(),
    ) {
        fun restricting(to: Set<Source>): Observation =
            Observation(
                statuses.filterKeys { it in to }, activeSources intersect to, completed.filterKeys { it in to },
                providerAttempts.filterKeys { it in to },
            )

        fun result(id: UUID, sources: Set<Source>): RequestResult? {
            val results = Source.entries.filter { it in sources }
                .mapNotNull { source -> completed[source]?.takeIf { it.requestID == id }?.requestResult }
            if (results.isEmpty() || results.size != sources.size) return null
            return results.firstOrNull { it is RequestResult.Failed }
                ?: if (RequestResult.Cancelled in results) RequestResult.Cancelled else RequestResult.Succeeded
        }
    }

    class Ticket internal constructor(
        val source: Source,
        val reason: Reason,
        val period: SchoolDataPeriod,
        private val limits: Limits,
        val attempt: Int,
        requestID: UUID?,
        private val diagnostics: FileRefreshDiagnostics,
        private val currentPeriod: () -> SchoolDataPeriod,
        private val now: () -> Double,
    ) {
        val id: UUID = UUID.randomUUID()
        val requestID: UUID = requestID ?: id
        private val lock = ReentrantLock()
        private val started = now()
        private var phaseStarted = started
        private var progressAt = started
        private var phase = Stage.access
        private var stopped: Failure? = null
        private var committing = false
        private var explicitlyCancelled = false
        private var abort: (() -> Unit)? = null
        private val acknowledgements = mutableListOf<() -> Unit>()
        private var acquisitionDate: Instant? = null
        private var analysisDate: Instant? = null
        private var committed = false
        private var sameContent = false
        @Volatile internal var attemptedAcquisition = false
        internal var retryAbandoned = false // Guarded by the pipeline lock.

        internal class SuccessDates(val acquired: Instant?, val parsed: Instant?)

        val completionStage: Stage
            get() = lock.withLock { if (sameContent && analysisDate == null) Stage.unchanged else Stage.succeeded }
        val reportedSameContent: Boolean get() = lock.withLock { sameContent }
        val permitsRetry: Boolean get() = lock.withLock { !explicitlyCancelled && period == currentPeriod() }
        val stage: Stage get() = lock.withLock { phase }
        internal val successDates: SuccessDates
            get() = lock.withLock { if (committed) SuccessDates(acquisitionDate, analysisDate) else SuccessDates(null, null) }

        fun unchanged() {
            lock.withLock { sameContent = true }
        }

        fun acquired() {
            lock.withLock { acquisitionDate = Instant.now() }
        }

        fun parsed() {
            lock.withLock { analysisDate = Instant.now() }
        }

        fun afterCommit(body: () -> Unit) {
            lock.withLock { acknowledgements += body }
        }

        fun didCommit() {
            val callbacks = lock.withLock {
                committed = true
                acknowledgements.toList().also { acknowledgements.clear() }
            }
            if (callbacks.isNotEmpty()) BackgroundWork.async { callbacks.forEach { it() } }
        }

        private fun evaluateLocked() {
            if (committing || stopped != null) return
            val tick = now()
            val expired = tick - started >= limits.overall ||
                (phase == Stage.access && tick - phaseStarted >= limits.access) ||
                (phase == Stage.acquiring && tick - progressAt >= limits.idle) ||
                (phase == Stage.parsing && tick - phaseStarted >= limits.parsing)
            if (expired) stopped = Failure.timedOut
        }

        fun enter(stage: Stage) {
            val advance = lock.withLock {
                evaluateLocked()
                val moves = stopped == null && phase != stage
                if (moves) {
                    phase = stage
                    phaseStarted = now()
                    progressAt = phaseStarted
                }
                moves
            }
            if (advance) {
                diagnostics.record(FileRefreshDiagnostics.Step.pipelineStage, source, requestID, reason, stage, attempt)
            }
        }

        fun progress() {
            lock.withLock {
                evaluateLocked()
                if (stopped == null) progressAt = now()
            }
        }

        /** What stops the provider's blocking call. Runs at once when this ticket has already stopped. */
        fun onAbort(body: (() -> Unit)?) {
            val late = lock.withLock {
                val running = stopped == null
                abort = if (running) body else null
                if (running) null else body
            }
            if (late != null) BackgroundWork.async(late)
        }

        private fun takeAbortLocked(): (() -> Unit)? = abort.also { abort = null }

        fun cancel(): Boolean {
            var callback: (() -> Unit)? = null
            val canStop = lock.withLock {
                explicitlyCancelled = true
                if (!committing) {
                    stopped = Failure.cancelled
                    callback = takeAbortLocked()
                }
                !committing
            }
            callback?.let { BackgroundWork.async(it) }
            return canStop
        }

        fun check() {
            var callback: (() -> Unit)? = null
            val failure = lock.withLock {
                evaluateLocked()
                if (stopped != null) callback = takeAbortLocked()
                stopped
            }
            callback?.let { BackgroundWork.async(it) }
            if (failure != null) throw failure
        }

        /** Cancelling before this point rejects the save; cancelling after it cannot undo the save. */
        fun beginCommit(period: SchoolDataPeriod) {
            lock.withLock {
                evaluateLocked()
                stopped?.let { throw it }
                if (this.period != period) throw Failure.stale
                committing = true
                phase = Stage.saving
            }
        }
    }

    private class Backoff(val id: UUID, val started: Double, val timer: Future<*>, val cleanup: () -> Unit)

    private class ResultBox<T> {
        @Volatile var value: Result<T>? = null
    }

    private class Cleanup(private var action: (() -> Unit)?) {
        fun run() {
            val pending = synchronized(this) { action.also { action = null } }
            if (pending != null) BackgroundWork.async(pending)
        }
    }

    private val lock = ReentrantLock()
    private val intents = mutableMapOf<Source, Long>()
    private val active = mutableMapOf<Source, Ticket>()
    private val states = mutableMapOf<Source, Status>()
    private val completions = mutableMapOf<Source, Status>()
    private val providerAttempts = mutableMapOf<Source, Status>()
    private val checkOperations = mutableMapOf<Source, FileCheckOperation>()
    private val backoffs = mutableMapOf<Source, Backoff>()
    private val published = MutableStateFlow(Observation())

    /** Changes with every stage. Only screens that show a file's state should collect it. */
    val observations: StateFlow<Observation> = published.asStateFlow()

    /** Dispatch and completion can both fall between two UI polls. Keep the answer on its operation. */
    internal fun bind(source: Source, operation: FileCheckOperation) {
        lock.withLock { checkOperations[source] = operation }
    }

    val intentSnapshot: Map<Source, Long>
        get() = lock.withLock { Source.entries.associateWith { intents[it] ?: 0L } }
    val activeSources: Set<Source> get() = lock.withLock { active.keys.toSet() }
    val snapshot: Map<Source, Status> get() = observation.statuses
    val observation: Observation
        get() {
            var expired = false
            val result = lock.withLock {
                expired = expireBackoffsLocked()
                observationLocked()
            }
            if (expired) publishChange()
            return result
        }

    private fun observationLocked() = Observation(states.toMap(), active.keys.toSet(), completions.toMap(), providerAttempts.toMap())

    private fun publishChange() {
        lock.withLock { published.value = observationLocked() }
    }

    fun isRecovering(source: Source): Boolean = lock.withLock { source in active }

    private fun changeState(source: Source, ticket: UUID, change: (Status) -> Status): Boolean {
        val status = states[source]?.takeIf { it.id == ticket } ?: return false
        states[source] = change(status)
        return true
    }

    private fun raiseIntent(source: Source) {
        intents[source] = (intents[source] ?: 0L) + 1
    }

    fun cancel(vararg sources: Source) = cancel(sources, requestID = null)

    internal fun cancelCheck(source: Source, requestID: UUID) = cancel(arrayOf(source), requestID)

    /** The last consumer left. Keep the timeout and reservation, but do not retry after the worker exits. */
    internal fun abandonTimedOutRetry(source: Source, requestID: UUID): Boolean = lock.withLock {
        val ticket = active[source] ?: return false
        val status = states[source] ?: return false
        if (ticket.requestID != requestID || status.stage != Stage.timedOut || !status.waitingForWorker) return false
        ticket.retryAbandoned = true
        true
    }

    internal fun cancelRefreshRetry(source: Source) {
        val status = lock.withLock { states[source] } ?: return
        if (status.reason != Reason.automatic && status.reason != Reason.manual) return
        if (status.stage == Stage.queued || status.waitingForWorker || status.attempt > 0) {
            cancelCheck(source, status.requestID)
        }
    }

    private fun cancel(sources: Array<out Source>, requestID: UUID?) {
        var changed = false
        lock.withLock {
            for (source in sources) {
                if (requestID != null && active[source]?.requestID != requestID) continue
                raiseIntent(source)
                val ticket = active[source] ?: continue
                val stopped = ticket.cancel()
                val pending = backoffs[source]
                if (pending != null && pending.id == ticket.id) {
                    pending.timer.cancel(false)
                    backoffs.remove(source)
                    active.remove(source)
                    if (changeState(source, ticket.id) { it.copy(waitingForWorker = false, stage = Stage.cancelled) }) {
                        completeLocked(source, RequestResult.Cancelled, Instant.now())
                    }
                    pending.cleanup()
                    changed = true
                }
                if (stopped && states[source]?.stage != Stage.cancelled) {
                    changed = changeState(source, ticket.id) { it.copy(stage = Stage.cancelled) } || changed
                }
            }
        }
        if (changed) publishChange()
    }

    fun clearTerminalStatus(source: Source) {
        lock.withLock {
            raiseIntent(source)
            active[source]?.cancel()
            backoffs.remove(source)?.let { pending ->
                pending.timer.cancel(false)
                if (active[source]?.id == pending.id) active.remove(source)
                pending.cleanup()
            }
            forgetLocked(source)
        }
        publishChange()
    }

    fun clearStatuses(vararg sources: Source) {
        lock.withLock { sources.forEach(::forgetLocked) }
        publishChange()
    }

    private fun forgetLocked(source: Source) {
        states.remove(source)
        completions.remove(source)
        providerAttempts.remove(source)
        checkOperations.remove(source)
    }

    /**
     * Called on an [OwnerQueue], never on the main thread. [work] and [cleanup] own only an isolated copy, so a stuck
     * job cannot hold the queue forever. [commit] runs on the queue.
     */
    fun <T> run(
        source: Source,
        reason: Reason,
        period: SchoolDataPeriod,
        cancelled: () -> Unit,
        registerCancellation: (Ticket) -> Unit = {},
        work: (Ticket) -> T,
        cleanup: () -> Unit,
        retryQueue: OwnerQueue? = null,
        requestID: UUID? = null,
        budgetStartedAt: Double? = null,
        expectedIntent: Long? = null,
        commit: (T, Ticket) -> Unit,
    ) {
        val job = Job(
            source, reason, period, cancelled, registerCancellation, work, Cleanup(cleanup)::run, retryQueue, requestID,
            budgetStartedAt ?: now(), expectedIntent, commit,
        )
        attempt(job, number = 0, replacing = null)
    }

    private class Job<T>(
        val source: Source,
        val reason: Reason,
        val period: SchoolDataPeriod,
        val cancelled: () -> Unit,
        val registerCancellation: (Ticket) -> Unit,
        val work: (Ticket) -> T,
        val cleanup: () -> Unit,
        val retryQueue: OwnerQueue?,
        var requestID: UUID?,
        val budgetStartedAt: Double,
        var expectedIntent: Long?,
        val commit: (T, Ticket) -> Unit,
    )

    private fun <T> attempt(job: Job<T>, number: Int, replacing: Ticket?) {
        val source = job.source
        val ticket = reserve(job, number, replacing)
        publishChange()
        val signal = Semaphore(0)
        val box = ResultBox<T>()
        var launched = false
        try {
            job.registerCancellation(ticket)
            job.cancelled()
            ticket.check()
            launched = true
            BackgroundWork.async {
                box.value = runCatching {
                    ticket.check()
                    job.work(ticket)
                }
                signal.release()
            }
            var result: Result<T>? = null
            while (result == null) {
                try {
                    job.cancelled()
                } catch (error: Throwable) {
                    ticket.cancel()
                    throw error
                }
                ticket.check()
                update(source, ticket, ticket.stage)
                if (signal.tryAcquire(50, TimeUnit.MILLISECONDS)) result = box.value
            }
            val value = result.getOrThrow()
            ticket.check()
            job.cancelled()
            update(source, ticket, Stage.saving)
            job.commit(value, ticket)
            finish(source, ticket, ticket.completionStage, waiting = false)
            job.cleanup()
        } catch (error: Throwable) {
            failed(job, number, ticket, error, waiting = launched && box.value == null, signal = signal)
            throw error
        }
    }

    private fun <T> reserve(job: Job<T>, number: Int, replacing: Ticket?): Ticket {
        val source = job.source
        if (job.period != currentPeriod()) {
            if (replacing != null) finish(source, replacing, Stage.cancelled, waiting = false, recordCompletion = false)
            job.cleanup()
            throw Failure.stale
        }
        val remaining = limits.copy(overall = maxOf(0.0, limits.overall - (now() - job.budgetStartedAt)))
        val ticket = Ticket(source, job.reason, job.period, remaining, number, job.requestID, diagnostics, currentPeriod, now)
        job.requestID = ticket.requestID
        val rejection = lock.withLock {
            val intent = intents[source] ?: 0L
            val expected = job.expectedIntent ?: intent
            job.expectedIntent = expected
            when {
                expected != intent -> {
                    if (replacing != null && active[source]?.id == replacing.id) active.remove(source)
                    Failure.stale
                }
                replacing != null && active[source]?.id != replacing.id -> Failure.stale
                replacing != null && !replacing.permitsRetry -> Failure.cancelled
                replacing == null && source in active -> Failure.recovering
                else -> {
                    backoffs.remove(source)?.timer?.cancel(false)
                    active[source] = ticket
                    val old = states[source]
                    states[source] = Status(
                        id = ticket.id, requestID = ticket.requestID, reason = job.reason, stage = Stage.access, attempt = number,
                        startedAt = Instant.now(), checkedAt = old?.checkedAt, acquiredAt = old?.acquiredAt, parsedAt = old?.parsedAt,
                    )
                    null
                }
            }
        }
        if (rejection != null) {
            if (rejection === Failure.cancelled && replacing != null) {
                finish(source, replacing, Stage.cancelled, waiting = false, recordCompletion = false)
            }
            job.cleanup()
            throw rejection
        }
        return ticket
    }

    private fun <T> failed(job: Job<T>, number: Int, ticket: Ticket, error: Throwable, waiting: Boolean, signal: Semaphore) {
        val source = job.source
        val terminal = when {
            error === Failure.timedOut -> Stage.timedOut
            FileOperationOutcome.isCancellation(error) || error === Failure.stale -> Stage.cancelled
            else -> Stage.failed
        }
        val mayRetry = isTransient(error, ticket.stage) && job.reason != Reason.background && job.reason != Reason.review &&
            number < limits.retries && job.retryQueue != null
        val problem = if (terminal == Stage.failed && error is MaterialError) AcquisitionProblem(error) else null
        val message = FileOperationOutcome.message(error)
        finish(source, ticket, terminal, waiting || mayRetry, acquisitionProblem = problem, failureMessage = message)

        // The file stays reserved while a retry waits: the old provider call must end before a new attempt starts.
        fun afterExit() {
            val queue = job.retryQueue
            if (mayRetry && queue != null && scheduleBackoffExpiry(job, ticket)) {
                queue.asyncAfter(limits.retryDelay) { retry(job, number + 1, ticket) }
                return
            }
            val stage = when {
                !ticket.permitsRetry -> Stage.cancelled
                mayRetry -> Stage.timedOut
                else -> terminal
            }
            finish(source, ticket, stage, waiting = false, recordCompletion = false, failureMessage = message)
            job.cleanup()
        }
        if (waiting) {
            BackgroundWork.async {
                signal.acquireUninterruptibly()
                afterExit()
            }
        } else {
            afterExit()
        }
    }

    private fun <T> retry(job: Job<T>, number: Int, ticket: Ticket) {
        if (!ticket.permitsRetry) {
            job.cleanup()
            finish(job.source, ticket, Stage.cancelled, waiting = false, recordCompletion = false)
            return
        }
        try {
            attempt(job, number, replacing = ticket)
        } catch (_: Exception) {
            // Each attempt publishes its own final state.
        }
    }

    private fun <T> scheduleBackoffExpiry(job: Job<T>, ticket: Ticket): Boolean {
        val source = job.source
        val elapsed = now() - job.budgetStartedAt
        val reserved = lock.withLock {
            val permitted = active[source]?.id == ticket.id && ticket.permitsRetry && !ticket.retryAbandoned &&
                elapsed + limits.retryDelay < limits.overall
            if (permitted) {
                changeState(source, ticket.id) { it.copy(stage = Stage.queued, waitingForWorker = false) }
                val timer = BackgroundWork.repeating(limits.overall - elapsed, 0.05) {
                    if (lock.withLock { expireBackoffsLocked() }) publishChange()
                }
                backoffs[source] = Backoff(ticket.id, job.budgetStartedAt, timer, job.cleanup)
            }
            permitted
        }
        if (reserved) publishChange()
        return reserved
    }

    private fun expireBackoffsLocked(): Boolean {
        val expired = backoffs.filterValues { now() - it.started >= limits.overall }
        for ((source, pending) in expired) {
            pending.timer.cancel(false)
            backoffs.remove(source)
            if (active[source]?.id == pending.id) {
                active.remove(source)?.cancel()
                val completedAt = Instant.now()
                val current = changeState(source, pending.id) {
                    it.copy(stage = Stage.timedOut, waitingForWorker = false, finishedAt = completedAt)
                }
                if (current) completeLocked(source, RequestResult.Failed(Failure.timedOut.localizedDescription), completedAt)
            }
            pending.cleanup()
        }
        return expired.isNotEmpty()
    }

    private fun update(source: Source, ticket: Ticket, stage: Stage) {
        val changed = lock.withLock {
            states[source]?.stage != stage && changeState(source, ticket.id) { it.copy(stage = stage) }
        }
        if (changed) publishChange()
    }

    private fun finish(
        source: Source,
        ticket: Ticket,
        stage: Stage,
        waiting: Boolean,
        recordCompletion: Boolean = true,
        acquisitionProblem: AcquisitionProblem? = null,
        failureMessage: String? = null,
    ) {
        val dates = ticket.successDates
        lock.withLock {
            val status = states[source]
            if (status != null && status.id == ticket.id && status.requestFinishedAt == null) {
                val completedAt = Instant.now()
                states[source] = status.copy(
                    checkedAt = dates.acquired ?: status.checkedAt,
                    acquiredThisAttempt = dates.acquired != null,
                    attemptedAcquisition = ticket.attemptedAcquisition,
                    sameContent = ticket.reportedSameContent,
                    acquiredAt = dates.acquired ?: status.acquiredAt,
                    parsedAt = dates.parsed ?: status.parsedAt,
                    acquisitionProblem = acquisitionProblem ?: status.acquisitionProblem,
                    stage = stage,
                    waitingForWorker = waiting,
                    finishedAt = completedAt,
                )
                if (!waiting) completeLocked(source, requestResult(stage, failureMessage), completedAt)
            }
            if (!waiting && active[source]?.id == ticket.id) {
                active.remove(source)
                if (backoffs[source]?.id == ticket.id) backoffs.remove(source)?.timer?.cancel(false)
            }
        }
        if (recordCompletion) {
            diagnostics.record(
                FileRefreshDiagnostics.Step.pipelineFinished, source, ticket.requestID, ticket.reason, stage, ticket.attempt,
            )
        }
        publishChange()
    }

    private fun requestResult(stage: Stage, failureMessage: String?): RequestResult = when (stage) {
        Stage.succeeded, Stage.unchanged -> RequestResult.Succeeded
        Stage.cancelled -> RequestResult.Cancelled
        Stage.timedOut -> RequestResult.Failed(Failure.timedOut.localizedDescription)
        else -> RequestResult.Failed(failureMessage ?: MaterialError.Code.unavailable.localizedDescription)
    }

    private fun completeLocked(source: Source, result: RequestResult, date: Instant) {
        val status = states[source]?.copy(requestFinishedAt = date, requestResult = result) ?: return
        states[source] = status
        completions[source] = status
        // A timeout cannot commit its acquisition record. Local work must not hide that attempt.
        if (status.attemptedAcquisition || status.acquiredThisAttempt) providerAttempts[source] = status
        if (checkOperations[source]?.id == status.requestID) checkOperations.remove(source)?.result = status
    }

    companion object {
        /** The files whose original was read since the last call; their monitoring may be registered again. */
        fun claimMonitorRegistrations(outcomes: Map<Source, Status>, handled: MutableMap<Source, UUID>): Set<Source> {
            val claimed = outcomes.filter { (source, status) -> status.canRetryMonitorRegistration && handled[source] != status.id }
            claimed.forEach { (source, status) -> handled[source] = status.id }
            return claimed.keys.toSet()
        }

        fun isTransient(error: Throwable, stage: Stage): Boolean {
            if (stage != Stage.access && stage != Stage.acquiring) return false
            return error === Failure.timedOut || (error as? MaterialError)?.code == MaterialError.Code.providerReadFailed
        }
    }
}
