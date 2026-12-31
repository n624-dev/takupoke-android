package jp.n624.takupoke.core.events

import jp.n624.takupoke.core.common.BoundedHTTPResponse
import jp.n624.takupoke.core.common.HttpNetwork
import jp.n624.takupoke.core.common.HttpRequest
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.pdf.PDFAnalysis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import java.io.IOException
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.UUID

data class SchoolEventsState(
    val saved: Map<Int, SavedSchoolEvents> = emptyMap(),
    val ready: Boolean = false,
    val busy: Boolean = false,
    val failed: Boolean = false,
    val message: String? = null,
    val operationYear: Int? = null,
    val lastOperationWasCancelled: Boolean = false,
    val failedCacheYears: Set<Int> = emptySet(),
    val sourceStatuses: Map<Int, SavedSchoolEventsSourceStatus> = emptyMap(),
    val sourceErrors: Map<Int, String> = emptyMap(),
    /** Changes when a presentation that depends on the time or on a running check must be read again. */
    val sourcePresentationRevision: Int = 0,
    /** All saved years as one timetable input. */
    val analysis: PDFAnalysis? = null,
    /** Changes only together with the content of [analysis]. */
    val scheduleGeneration: UUID = UUID.randomUUID(),
) {
    /** A failure to open storage has no year and applies to every selection. */
    fun messageFor(year: Int?): String? = message?.takeIf { operationYear == null || operationYear == year }
}

/**
 * Saved school events, their hourly conditional check, and the state of the school's original PDF as the API
 * reports it. The school's site itself is never contacted.
 *
 * Confined to one thread: [scope] must use the main dispatcher (or one test dispatcher), and every function is
 * called there. Files are read and written on [io].
 */
class SchoolEventsModel(
    private val storeRoot: Path,
    private val network: HttpNetwork,
    private val scope: CoroutineScope,
    private val eventsEndpoint: String = "https://takupoke-api.n624.jp/events",
    private val preferredFormat: SchoolEventsFormat = SchoolEventsFormat.v2,
    private val legacy: LegacySchoolEvents? = null,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val now: () -> Instant = Instant::now,
    private val waitForSourceExpiry: suspend (Duration) -> Unit = { delay(minOf(it, Duration.ofDays(1)).toMillis()) },
    private val waitForSourceRetry: suspend (Duration) -> Unit = { delay(it.toMillis()) },
    private val canAccessData: () -> Boolean = { true },
    startsActive: Boolean = true,
) {
    private val mutable = MutableStateFlow(SchoolEventsState())
    val state: StateFlow<SchoolEventsState> = mutable.asStateFlow()

    val saved get() = mutable.value.saved
    val ready get() = mutable.value.ready
    val busy get() = mutable.value.busy
    val failed get() = mutable.value.failed
    val message get() = mutable.value.message
    val failedCacheYears get() = mutable.value.failedCacheYears
    val sourceStatuses get() = mutable.value.sourceStatuses
    val sourceErrors get() = mutable.value.sourceErrors
    val analysis get() = mutable.value.analysis
    val scheduleGeneration get() = mutable.value.scheduleGeneration
    val lastOperationWasCancelled get() = mutable.value.lastOperationWasCancelled

    var projectionBuildCount = 0
        private set

    private enum class Demand { automatic, source, forcedSource, manual }

    private class Request(val background: Boolean, val checksBody: Boolean, val checksSource: Boolean) {
        lateinit var job: Job

        /** False when the check failed or was cancelled. */
        val result = CompletableDeferred<Boolean>()
        val isCancelled: Boolean get() = job.isCancelled
    }

    private val requests = mutableMapOf<Int, Request>()
    private val states = mutableMapOf<Int, SchoolEventsRefreshState>()
    private val failedBodyYears = mutableSetOf<Int>()
    private val pausedYears = mutableSetOf<Int>()
    private var store: SchoolEventsStore? = null
    private var active = startsActive
    private var reachable = true
    private var automaticEnabled = false
    private var loading: Job? = null
    private var wakeup: Job? = null
    private var wakeupAt: Instant? = null
    private var manualYear: Int? = null
    private var backgroundActive = false

    /** One write at a time, in the order they were requested. */
    private val writer = io.limitedParallelism(1)

    private fun update(change: (SchoolEventsState) -> SchoolEventsState) {
        mutable.value = change(mutable.value)
    }

    private fun presentationChanged() =
        update { it.copy(sourcePresentationRevision = it.sourcePresentationRevision + 1) }

    val cacheWarning: String? get() = SchoolEventsAvailableLoad.warning(failedCacheYears)

    val sourceCheckMessage: String?
        get() = saved.keys.sorted().mapNotNull { year ->
            sourcePresentation(year)?.warningMessage?.let { tr("%@年度：%@", year.toString(), it) }
        }.joinToString("\n").ifEmpty { null }

    fun sourcePresentation(year: Int): SchoolEventsSourcePresentation? {
        val current = saved[year] ?: return null
        val refresh = states[year]
        val retry = when {
            refresh == null -> null
            refresh.targetMismatch -> mismatchMessage()
            isAutomaticRefreshEnabled(year) && refresh.source.retryAt != null && refresh.followUpAt == null ->
                tr("元PDFの状態を確認できません。後で自動確認します。")
            else -> null
        }
        return SchoolEventsSourcePresentation.make(
            current, sourceStatuses[year], sourceErrors[year] ?: retry, now(),
            firstFailureAt = refresh?.source?.firstFailureAt, checking = isChecking(year),
        )
    }

    fun isChecking(year: Int): Boolean = runningRequest(year) != null

    internal fun isCheckingBody(year: Int): Boolean = runningRequest(year)?.checksBody == true

    internal fun isCheckingSource(year: Int): Boolean = runningRequest(year)?.checksSource == true

    internal fun hasTargetMismatch(year: Int): Boolean = states[year]?.targetMismatch == true

    /** Finished school years keep their events and are checked only when the user asks. */
    fun isAutomaticRefreshEnabled(year: Int): Boolean = year >= SchoolDataPeriod.current(now()).schoolYear

    fun didFailBodyCheck(year: Int): Boolean = year in failedBodyYears || states[year]?.body?.firstFailureAt != null

    fun didFailCheck(year: Int): Boolean = if (ready) didFailBodyCheck(year) || year in sourceErrors else failed

    private fun runningRequest(year: Int): Request? = requests[year]?.takeUnless { it.isCancelled }

    /** Reads the saved years once; does nothing when they are ready or already being read. */
    fun beginLoading() {
        if (ready || loading != null || !canAccessData()) return
        val job = scope.launch(start = CoroutineStart.LAZY) { load() }
        loading = job
        job.invokeOnCompletion { if (loading === job) loading = null }
        job.start()
    }

    private suspend fun load() {
        val snapshot = try {
            withContext(io) { SchoolEventsStore.read(storeRoot, preferredFormat, legacy) }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
        if (!canAccessData() || ready) return
        if (snapshot == null) {
            update { it.copy(failed = true, message = tr("保存済みの学校行事を読み取れません。端末内の結果は削除していません。")) }
            return
        }
        store = snapshot.store
        states.clear()
        states.putAll(snapshot.states)
        update {
            withSaved(it, snapshot.available.saved).copy(
                sourceStatuses = snapshot.statuses, sourceErrors = snapshot.errors,
                failedCacheYears = snapshot.available.failedYears, ready = true, failed = false, message = null,
            )
        }
        if (automaticEnabled) reevaluate() else scheduleWakeup()
    }

    /** Like [beginLoading]. The result arrives in [state]; use [waitForLoad] to continue after it. */
    fun loadIfNeeded() = beginLoading()

    suspend fun waitForLoad() {
        loading?.join()
    }

    /**
     * Events are public and stay during retention recovery. Only a pending read is dropped; years that are
     * already validated remain available to countdowns.
     */
    fun resetForRetention() {
        val job = loading
        loading = null
        job?.cancel()
    }

    fun refreshAtStartup() {
        automaticEnabled = true
        reevaluate()
    }

    fun setSourceChecksActive(active: Boolean) {
        if (active == this.active) return
        this.active = active
        if (active) {
            pausedYears.clear()
            reevaluate()
        } else {
            cancelWakeup()
            requests.values.filter { !it.background }.forEach { it.job.cancel() }
        }
    }

    fun setNetworkReachable(reachable: Boolean) {
        if (reachable == this.reachable) return
        this.reachable = reachable
        if (reachable) reevaluate() else scheduleWakeup()
    }

    /** Starts every due check, for example after returning to the app. */
    fun reevaluate() {
        if (!active) return
        if (!ready) return beginLoading()
        presentationChanged()
        if (automaticEnabled) {
            saved.keys.sorted().forEach { start(it, Demand.automatic) }
        } else {
            states.filterValues { it.followUpAt != null }.keys.forEach { start(it, Demand.source) }
        }
        scheduleWakeup()
    }

    /** The running or started check, or null when none is due. */
    fun checkSource(year: Int, force: Boolean = false): Deferred<Boolean>? =
        start(year, if (force) Demand.forcedSource else Demand.source)?.result

    /** Checks the events and the original PDF's state. The returned job ends when this manual check has its answer. */
    fun fetch(year: Int): Job? {
        beginLoading()
        if (!ready || manualYear != null || year !in 1900..9998) return null
        update { it.copy(operationYear = year, failed = false, message = null, lastOperationWasCancelled = false) }
        val request = start(year, Demand.manual)
        if (request == null) {
            failedBodyYears.add(year)
            update { it.copy(failed = true, message = SchoolEventsError.Unavailable().message) }
            presentationChanged()
            return null
        }
        manualYear = year
        update { it.copy(busy = true) }
        val job = scope.launch(start = CoroutineStart.LAZY) { finishManualCheck(year, request) }
        job.invokeOnCompletion {
            manualYear = null
            update { it.copy(busy = false) }
        }
        job.start()
        return job
    }

    private suspend fun finishManualCheck(year: Int, request: Request) {
        var succeeded = request.result.await()
        if (lastOperationWasCancelled) return
        // The manual check may have joined an automatic one that covers only one of the two questions.
        if (!request.checksBody && !request.isCancelled && message == null) {
            start(year, Demand.manual)?.let { succeeded = it.result.await() }
        } else if (!request.checksSource && !request.isCancelled) {
            start(year, Demand.forcedSource)?.let { succeeded = it.result.await() && succeeded }
        }
        if (lastOperationWasCancelled || succeeded || message != null) return
        val problem = if (request.isCancelled) SchoolEventsError.Cancelled() else SchoolEventsError.Unavailable()
        update { it.copy(failed = true, message = problem.message) }
    }

    fun cancel() {
        val manual = manualYear
        val years = if (manual != null) {
            update {
                it.copy(failed = false, lastOperationWasCancelled = true, message = SchoolEventsError.Cancelled().message)
            }
            setOf(manual)
        } else {
            requests.keys + states.filterValues { it.followUpAt != null }.keys
        }
        pausedYears.addAll(years)
        for (year in years) {
            requests[year]?.job?.cancel()
            states[year]?.takeIf { it.followUpAt != null }?.let { record(it.withoutFollowUp()) }
        }
        cancelWakeup()
        if (years.isNotEmpty()) scheduleWakeup()
    }

    /** One check of every due year. No timer or repeated source request belongs to a background run. */
    suspend fun refreshInBackground(): Boolean {
        if (backgroundActive || !canAccessData()) return false
        if (!ready) {
            beginLoading()
            waitForLoad()
        }
        if (!ready || backgroundActive || !canAccessData()) return false
        backgroundActive = true
        try {
            var succeeded = true
            for (year in saved.keys.sorted()) {
                currentCoroutineContext().ensureActive()
                if (!canAccessData()) return false
                val existing = runningRequest(year)
                val request = start(year, Demand.automatic, background = true) ?: continue
                try {
                    if (!request.result.await()) succeeded = false
                } catch (error: CancellationException) {
                    if (existing == null) request.job.cancel()
                    throw error
                }
            }
            return succeeded
        } finally {
            backgroundActive = false
        }
    }

    private fun nextBodyCheck(current: SavedSchoolEvents, state: SchoolEventsRefreshState, at: Instant): Instant {
        val last = current.lastEventsCheckedAt?.takeIf { current.payload.format == preferredFormat && it <= at }
        return maxOf(last?.plus(bodyInterval) ?: at, state.body.retryAt ?: Instant.MIN)
    }

    private fun nextSourceCheck(current: SavedSchoolEvents, state: SchoolEventsRefreshState, at: Instant): Instant {
        // A fresh checking response owns its bounded follow-up schedule.
        // A failure in that cycle clears the follow-up before setting backoff.
        state.followUpAt?.let { return it }
        val cached = sourceStatuses[current.payload.schoolYear]?.takeIf { it.matches(current) }
        val response = cached?.response
        val regular = when {
            cached == null || response == null || cached.receivedAt > at -> at
            // The server marks an ended comparison as stale and unknown; it is still a settled answer.
            response.sourceLink == SchoolEventsSourceStatus.SourceLink.Ended ||
                !response.checking && !response.stale && response.status.isObservation -> cached.nextRegularCheck
            response.checking && state.source.retryAt == null -> cached.receivedAt + SchoolEventsRefreshState.followUpInterval
            else -> at
        }
        val waitsForServer = response != null && !response.checking && state.source.retryAt != null &&
            response.status == SchoolEventsSourceStatus.Status.unavailable
        val serverWait = SchoolEventsSourceStatus.date(response?.nextAttemptAt)
            ?.takeIf { waitsForServer && it <= at + Duration.ofDays(8) }
        return listOfNotNull(regular, state.source.retryAt, serverWait).max()
    }

    private fun cancelWakeup() {
        val job = wakeup
        wakeup = null
        wakeupAt = null
        job?.cancel()
    }

    private class Deadline(val at: Instant, val followUp: Boolean)

    private fun scheduleWakeup() {
        if (!active || !ready) return cancelWakeup()
        val date = now()
        val next = saved.filterKeys(::isAutomaticRefreshEnabled)
            .flatMap { (year, current) -> deadlines(year, current, date) }
            .minByOrNull { it.at } ?: return cancelWakeup()
        if (wakeupAt == next.at) return
        cancelWakeup()
        wakeupAt = next.at
        val wait = if (next.followUp) waitForSourceRetry else waitForSourceExpiry
        wakeup = scope.launch {
            // Let the caller finish first, also when the deadline has already passed.
            yield()
            wait(maxOf(Duration.ZERO, Duration.between(date, next.at)))
            ensureActive()
            wakeup = null
            wakeupAt = null
            reevaluate()
        }
    }

    /** Times at which a check becomes due or a shown state expires. */
    private fun deadlines(year: Int, current: SavedSchoolEvents, date: Instant): List<Deadline> {
        val state = states[year] ?: return emptyList()
        val found = mutableListOf<Deadline>()
        if (year !in pausedYears && !isChecking(year) && reachable && canAccessData()) {
            if (automaticEnabled) found += Deadline(nextBodyCheck(current, state, date), false)
            if (automaticEnabled || state.followUpAt != null) {
                found += Deadline(nextSourceCheck(current, state, date), state.followUpAt != null)
            }
        }
        val cached = sourceStatuses[year]?.takeIf { it.matches(current) }
        val success = SchoolEventsSourceStatus.date(cached?.successfulResponse?.lastSuccessAt)
        val failureAnchor = state.source.firstFailureAt?.let { success ?: it }
        listOfNotNull(
            cached?.let { it.receivedAt + it.lifetime },
            success?.plus(observationLifetime),
            failureAnchor?.plus(Duration.ofHours(48)),
        ).filter { it > date }.mapTo(found) { Deadline(it, state.followUpAt == it) }
        return found
    }

    private fun start(year: Int, demand: Demand, background: Boolean = false): Request? {
        val explicit = demand == Demand.manual || demand == Demand.forcedSource
        if (!ready || !(active || background) || !reachable || !canAccessData()) return null
        if (demand != Demand.manual && saved[year] == null) return null
        if (!explicit && (!isAutomaticRefreshEnabled(year) || year in pausedYears)) return null
        if (explicit) pausedYears.remove(year)
        runningRequest(year)?.let { return it }
        val date = now()
        var dueBody = demand == Demand.manual
        var dueSource = explicit
        val current = saved[year]
        val previous = states[year]
        if (current != null && previous != null) {
            val state = previous.adjustedClock(date)
            record(state)
            if (demand == Demand.automatic) dueBody = nextBodyCheck(current, state, date) <= date
            dueSource = dueSource || nextSourceCheck(current, state, date) <= date
        }
        if (!dueBody && !dueSource) return null
        val request = Request(background, dueBody, dueSource)
        request.job = scope.launch(start = CoroutineStart.LAZY) {
            finished(year, request, refresh(year, dueBody, dueSource, demand, background))
        }
        // Also reached when the job was cancelled, even before it ran.
        request.job.invokeOnCompletion { finished(year, request, false) }
        requests[year] = request
        presentationChanged()
        request.job.start()
        return request
    }

    /** Frees the year before the result is delivered, so that its receiver can start the next check. */
    private fun finished(year: Int, request: Request, succeeded: Boolean) {
        if (requests[year] === request) {
            requests.remove(year)
            presentationChanged()
            scheduleWakeup()
        }
        request.result.complete(succeeded)
    }

    /** The check times stay correct in this process even if writing them fails. */
    private fun record(value: SchoolEventsRefreshState) {
        val year = value.target.year
        if (states[year] == value) return
        states[year] = value
        val store = store ?: return
        scope.launch(writer) {
            try {
                store.saveRefreshState(value)
            } catch (_: IOException) {
                // No confirmed observation or check time depends on this write.
            } catch (_: SchoolEventsError) {
                // As above.
            }
        }
    }

    private suspend fun refresh(year: Int, body: Boolean, source: Boolean, demand: Demand, background: Boolean): Boolean {
        val explicit = demand == Demand.manual || demand == Demand.forcedSource
        if (!mayApply(year, explicit)) return false
        var bodySucceeded = true
        val retryAllowsReconciliation = states[year]?.body?.retryAt?.let { it <= now() } ?: true
        val checkedBody = body ||
            source && states[year]?.deferredReconciliation == true && retryAllowsReconciliation
        if (checkedBody) bodySucceeded = confirmBody(year, demand == Demand.manual, explicit)
        if (!mayApply(year, explicit)) return false
        val savedEvents = saved[year] ?: return bodySucceeded
        var state = states[year] ?: return bodySucceeded
        if (checkedBody && state.deferredReconciliation) {
            state = state.copy(deferredReconciliation = false)
            record(state)
        }
        if (!source && !(checkedBody && nextSourceCheck(savedEvents, state, now()) <= now())) return bodySucceeded

        if (state.followUpAt != null) {
            val remaining = state.followUpsRemaining ?: 0
            if (remaining > 0) {
                // Record request consumption before waiting on the response.
                state = state.copy(
                    followUpsRemaining = remaining - 1, followUpAt = now() + SchoolEventsRefreshState.followUpInterval,
                )
                record(state)
            } else if (!explicit) {
                recordSourceFailure(state, unfinishedMessage())
                return false
            } else {
                state = state.withoutFollowUp()
                record(state)
            }
        }
        return try {
            confirmSource(
                year, savedEvents, state, bodySucceeded,
                checkedBody = checkedBody, mayCheckBody = retryAllowsReconciliation, explicit = explicit, background = background,
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (mayApply(year, explicit)) states[year]?.let { recordSourceFailure(it, explanation(error, year)) }
            false
        }
    }

    /** Throws after a cancellation; false when a result may no longer be used for this year. */
    private suspend fun mayApply(year: Int, explicit: Boolean): Boolean {
        currentCoroutineContext().ensureActive()
        return (explicit || isAutomaticRefreshEnabled(year)) && canAccessData()
    }

    private suspend fun confirmSource(
        year: Int, savedEvents: SavedSchoolEvents, state: SchoolEventsRefreshState, bodyResult: Boolean,
        checkedBody: Boolean, mayCheckBody: Boolean, explicit: Boolean, background: Boolean,
    ): Boolean {
        val status = readSource(year, state.target.format ?: SchoolEventsFormat.v1)
        if (!mayApply(year, explicit)) return false
        val matches = status.matches(savedEvents)
        val observed = SchoolEventsSourceStatus.date(status.lastSuccessAt)
        val differs = matches && status.lastSuccessfulStatus == SchoolEventsSourceStatus.Status.sourceDiffers &&
            observed != null && observed <= now() && observed > (state.differenceCheckedAt ?: Instant.MIN)
        if (matches) {
            acceptSource(status, savedEvents)
            if (differs) states[year]?.let { record(it.copy(differenceCheckedAt = observed)) }
        } else {
            states[year]?.let { record(it.copy(targetMismatch = true)) }
        }
        if (matches && !differs) return bodyResult

        // A difference or another version may mean that newer events exist: check the events once.
        if (background || !checkedBody && !mayCheckBody) {
            if (!checkedBody) states[year]?.let { record(it.copy(deferredReconciliation = true)) }
            if (!matches) states[year]?.let { recordSourceFailure(it, mismatchMessage()) }
            return background && bodyResult && matches
        }
        val bodySucceeded = if (checkedBody) bodyResult else confirmBody(year, false, explicit)
        if (!mayApply(year, explicit)) return false
        val updated = saved[year] ?: return false
        if (savedEvents.payload.format == updated.payload.format && status.matches(updated)) {
            if (!matches) acceptSource(status, updated)
            return bodySucceeded
        }
        // One recheck after the body recovery. Never re-enter this path for its response.
        val rechecked = readSource(year, SchoolEventsSourceTarget(updated).format ?: SchoolEventsFormat.v1)
        if (!mayApply(year, explicit)) return false
        if (!rechecked.matches(updated)) {
            states[year]?.let { recordSourceFailure(it, mismatchMessage()) }
            return false
        }
        acceptSource(rechecked, updated)
        return bodySucceeded
    }

    private fun explanation(error: Exception, year: Int): String {
        val information = (error as? BoundedHTTPResponse.Failure)?.errorDescription ?: tr("元PDFの状態を確認できません。")
        return if (isAutomaticRefreshEnabled(year)) tr("%@後で自動確認します。保存済みの結果を表示しています。", information)
        else tr("%@保存済みの結果を表示しています。", information)
    }

    private fun mismatchMessage() = tr("APIと保存済み行事の配信版または元PDFが一致しません。後で自動確認します。")

    private fun unfinishedMessage() = tr("元PDFの確認結果をまだ取得できません。後で自動確認します。")

    private fun recordSourceFailure(value: SchoolEventsRefreshState, message: String) {
        record(value.withoutFollowUp().copy(source = value.source.failed(now())))
        update { it.copy(sourceErrors = it.sourceErrors + (value.target.year to message)) }
    }

    private suspend fun acceptSource(status: SchoolEventsSourceStatus, targeted: SavedSchoolEvents) {
        val year = status.schoolYear
        val store = store
        val state = states[year]
        if (store == null || state == null || state.target != SchoolEventsSourceTarget(targeted)) {
            throw SchoolEventsError.Unavailable()
        }
        val date = now()
        val observation = SchoolEventsSourceStatus.date(status.lastSuccessAt)
        if (observation != null && observation > date) throw SchoolEventsError.InvalidResponse()
        val cached = SavedSchoolEventsSourceStatus(date, status, state.target, sourceStatuses[year])
        withContext(NonCancellable) {
            withContext(writer) { store.saveSourceStatus(cached) }
            update { it.copy(sourceStatuses = it.sourceStatuses + (year to cached)) }
        }
        // A check cancelled during the write must not plan another request.
        currentCoroutineContext().ensureActive()

        val nextAttempt = SchoolEventsSourceStatus.date(status.nextAttemptAt)
        val confirmed = !status.checking && !status.stale && cached.previousSuccess == null && status.status.isObservation &&
            (nextAttempt == null || nextAttempt > date) &&
            observation != null && Duration.between(observation, date) < observationLifetime
        val firstFailure = state.source.firstFailureAt
        val afterFailure = firstFailure == null || observation != null && observation >= firstFailure
        if (status.sourceLink == SchoolEventsSourceStatus.SourceLink.Ended || confirmed && afterFailure) {
            record(state.withoutFollowUp().copy(source = SchoolEventsRetry(), targetMismatch = false))
            update { it.copy(sourceErrors = it.sourceErrors - year) }
        } else if (status.checking && state.followUpsRemaining != 0) {
            // The first request after a day reports the old result as stale while it starts the check.
            record(
                state.copy(
                    followUpsRemaining = state.followUpsRemaining ?: 3,
                    followUpAt = date + SchoolEventsRefreshState.followUpInterval,
                ),
            )
            update { it.copy(sourceErrors = it.sourceErrors - year) }
        } else {
            recordSourceFailure(
                state, if (status.checking) unfinishedMessage() else tr("元PDFの現在の更新状況は未確認です。後で自動確認します。"),
            )
        }
    }

    private suspend fun readSource(year: Int, format: SchoolEventsFormat): SchoolEventsSourceStatus {
        val request = request("$eventsEndpoint/source-status", year, format)
        val response = BoundedHTTPResponse.read(request, network, SchoolEventsSourceStatus.maximumBytes)
        if (response.statusCode != 200) throw SchoolEventsError.Unavailable()
        return SchoolEventsSourceStatus.decode(response.body, year)
    }

    private fun request(endpoint: String, year: Int, format: SchoolEventsFormat, etag: String? = null): HttpRequest {
        val query = "?schoolYear=$year" + if (format == SchoolEventsFormat.v2) "&format=v2" else ""
        val headers = mutableMapOf("Accept" to "application/json", "Cache-Control" to "no-cache")
        if (etag != null) headers["If-None-Match"] = etag
        return HttpRequest(endpoint + query, headers)
    }

    private suspend fun confirmBody(year: Int, manual: Boolean, explicit: Boolean): Boolean {
        try {
            val changed = fetchOne(year, explicit)
            failedBodyYears.remove(year)
            states[year]?.let { record(it.copy(body = SchoolEventsRetry())) }
            if (manualYear == year || manual) {
                val text = if (changed) tr("%@年度の学校行事を取得しました。", year.toString())
                else tr("%@年度の学校行事に更新はありません。", year.toString())
                update { it.copy(message = text) }
            }
            return true
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (!mayApply(year, explicit)) return false
            failedBodyYears.add(year)
            states[year]?.let { record(it.copy(body = it.body.failed(now()))) }
            if (manualYear == year || manual) {
                val text = (error as? BoundedHTTPResponse.Failure)?.errorDescription
                    ?: ((error as? SchoolEventsError) ?: SchoolEventsError.Unavailable()).message
                update { it.copy(failed = true, message = text) }
            }
            return false
        }
    }

    /** True when the events changed, false for a confirmed unchanged result. */
    private suspend fun fetchOne(year: Int, explicit: Boolean): Boolean {
        val stored = saved[year]?.takeIf { it.payload.format == preferredFormat }
        val sentETag = stored?.apiETag
        val response = BoundedHTTPResponse.read(
            request(eventsEndpoint, year, preferredFormat, sentETag), network, SchoolEventsPayload.maximumBytes,
        )
        val store = store
        if (!mayApply(year, explicit) || store == null) throw SchoolEventsError.Unavailable()
        val receivedETag = response.header("ETag")
        val date = now()
        if (SchoolEventsResponse.isNotModified(response.statusCode, response.body, sentETag, receivedETag, stored != null)) {
            saveBody(requireNotNull(stored).copy(lastEventsCheckedAt = date), store)
            return false
        }
        if (response.statusCode == 404) throw SchoolEventsError.UnsupportedYear()
        if (response.statusCode != 200) throw SchoolEventsError.Unavailable()
        if (receivedETag != null && !SchoolEventsResponse.validETag(receivedETag)) throw SchoolEventsError.InvalidResponse()
        val (payload, hash) = withContext(io) {
            SchoolEventsPayload.decode(response.body, year, preferredFormat) to sha256(response.body)
        }
        if (preferredFormat == SchoolEventsFormat.v2 && receivedETag != "W/\"$hash\"" && receivedETag != "\"$hash\"") {
            throw SchoolEventsError.InvalidResponse()
        }
        val dataVersion = "sha256-$hash"
        val storedVersion = stored?.dataVersion
        val unchanged = stored != null &&
            (if (storedVersion != null) storedVersion == dataVersion else stored.payload == payload)
        val fetchedAt = if (stored != null && unchanged) stored.fetchedAt else date
        saveBody(SavedSchoolEvents(fetchedAt, payload, receivedETag, dataVersion, lastEventsCheckedAt = date), store)
        return !unchanged
    }

    /** From the write on, the events are adopted together with their check state, even if the check is cancelled. */
    private suspend fun saveBody(events: SavedSchoolEvents, store: SchoolEventsStore) {
        currentCoroutineContext().ensureActive()
        withContext(NonCancellable) {
            try {
                withContext(writer) { store.save(events) }
            } catch (_: Exception) {
                throw SchoolEventsError.Storage()
            }
            val year = events.payload.schoolYear
            val target = SchoolEventsSourceTarget(events)
            if (states[year]?.target != target) {
                record(SchoolEventsRefreshState(target, preferredFormat))
                update { it.copy(sourceErrors = it.sourceErrors - year) }
            }
            update { withSaved(it, it.saved + (year to events)).copy(failedCacheYears = it.failedCacheYears - year) }
        }
    }

    private fun sha256(data: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

    /** Rebuilds the timetable input only when a year's content changed, not after an unchanged check. */
    private fun withSaved(state: SchoolEventsState, saved: Map<Int, SavedSchoolEvents>): SchoolEventsState {
        val changed = saved.size != state.saved.size || saved.any { (year, value) ->
            val previous = state.saved[year]
            val version = value.dataVersion
            val oldVersion = previous?.dataVersion
            when {
                previous == null -> true
                version != null && oldVersion != null -> version != oldVersion
                else -> value.payload != previous.payload
            }
        }
        if (!changed) return state.copy(saved = saved)
        val next = projectedAnalysis(saved)
        return state.copy(
            saved = saved, analysis = next,
            scheduleGeneration = if (state.analysis == next) state.scheduleGeneration else UUID.randomUUID(),
        )
    }

    private fun projectedAnalysis(saved: Map<Int, SavedSchoolEvents>): PDFAnalysis? {
        projectionBuildCount++
        val values = saved.values.sortedBy { it.payload.schoolYear }
        if (values.isEmpty()) return null
        return PDFAnalysis(
            version = PDFAnalysis.currentVersion(MaterialKind.events),
            kind = MaterialKind.events,
            sourceDigest = values.joinToString(":") { it.payload.sourcePdfSha256 },
            sourceName = "学校行事API",
            // PDFAnalysis requires a timestamp. This internal fallback never dates an event.
            parsedAt = values.mapNotNull { it.fetchedAt }.maxOrNull() ?: Instant.EPOCH,
            schoolYear = values.first().payload.schoolYear,
            term = null,
            lessons = emptyList(),
            events = values.flatMap { it.payload.projectedEvents },
            notices = emptyList(),
        )
    }

    private companion object {
        val bodyInterval: Duration = Duration.ofHours(1)
        val observationLifetime: Duration = Duration.ofHours(24)
    }
}
