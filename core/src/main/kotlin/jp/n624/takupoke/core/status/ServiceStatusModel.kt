package jp.n624.takupoke.core.status

import java.io.IOException
import java.time.Duration
import java.time.Instant
import jp.n624.takupoke.core.common.HttpNetwork
import jp.n624.takupoke.core.common.HttpRequest
import jp.n624.takupoke.core.common.HttpResponse
import jp.n624.takupoke.core.common.PreferenceStore
import jp.n624.takupoke.core.events.SchoolEventsSourcePresentation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

data class ServiceStatusState(
    val cache: ServiceStatusCache = ServiceStatusCache(),
    val checking: Boolean = false,
    val functional: Map<MonitoredService, FunctionalStatusSnapshot> = emptyMap(),
    val failedFunctional: Set<MonitoredService> = emptySet(),
    val eventPublisher: EventPublisherStatus = EventPublisherStatus(),
    /** Grows when something expires, so that screens read the time again. */
    val expirations: Int = 0,
) {
    fun featureStatus(id: String, service: MonitoredService, at: Instant): StatusPresentation {
        if (service in failedFunctional) return FunctionalStatusSnapshot.unknown
        return functional[service]?.featurePresentation(id, at) ?: FunctionalStatusSnapshot.unknown
    }

    fun onlineEventVersion(year: Int, format: String, at: Instant): FunctionalStatusSnapshot.EventVersion? {
        if (MonitoredService.api in failedFunctional) return null
        return functional[MonitoredService.api]?.eventVersion(year, format, at)
    }

    /**
     * The current version while the service information is valid; otherwise the last version seen
     * for this edition. The record can keep a check that already succeeded, but it is never taken
     * as a new observation (#237 ch.7).
     */
    fun recordedEventVersion(year: Int, format: String, at: Instant): FunctionalStatusSnapshot.EventVersion? =
        onlineEventVersion(year, format, at) ?: eventPublisher.observation(year, format)?.version

    /** [previous] is the school events model's own `sourcePresentation(year)`. */
    fun eventsPresentation(
        year: Int, format: String, previous: SchoolEventsSourcePresentation?, at: Instant,
    ): SchoolEventsSourcePresentation? =
        eventPublisher.presentation(year, format, onlineEventVersion(year, format, at), previous, at)
}

/**
 * The public status of the services. It sends no file or account data, and it uses the network only
 * while a screen observes it. Call it on the thread of [scope].
 */
class ServiceStatusModel(
    private val network: HttpNetwork,
    preferences: PreferenceStore,
    private val scope: CoroutineScope,
    private val now: () -> Instant = Instant::now,
) {
    private val archive = preferences.optionalString("serviceStatus.eventObservations.v1")
    private val mutableState = MutableStateFlow(ServiceStatusState(eventPublisher = EventPublisherStatus(archive.value)))
    val state: StateFlow<ServiceStatusState> = mutableState.asStateFlow()

    private var request: Job? = null
    private var expiry: Job? = null
    private val observers = mutableSetOf<Any>()

    fun beginObserving(owner: Any) {
        observers += owner
    }

    /** The last screen leaving, or the app going to the background, stops the network work. */
    fun endObserving(owner: Any) {
        observers -= owner
        if (observers.isEmpty()) stop()
    }

    /** Checks now, or waits for the check that is already running. */
    suspend fun refresh() {
        if (observers.isEmpty()) return
        val running = request
        if (running != null) {
            running.join()
            return
        }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val self = currentCoroutineContext().job
            try {
                check()
            } finally {
                if (request === self) {
                    request = null
                    mutableState.update { it.copy(checking = false) }
                }
            }
        }
        request = job
        mutableState.update { it.copy(checking = true) }
        job.start()
        job.join()
    }

    private suspend fun check() = coroutineScope {
        val functional = MonitoredService.entries.map { service -> service to async { downloadFunctional(service) } }
        try {
            val response = download(ENDPOINT, ServiceStatusSnapshot.MAXIMUM_BYTES, state.value.cache.etag)
            val cache = state.value.cache
            val next = if (response.statusCode == 304) {
                cache.revalidate(response.header("ETag"), now())
            } else {
                val snapshot = withContext(Dispatchers.Default) { ServiceStatusSnapshot.decode(response.body) { ensureActive() } }
                cache.accept(snapshot, usableETag(response), now())
            }
            mutableState.update { it.copy(cache = next) }
            scheduleExpiry()
        } catch (_: IOException) {
            mutableState.update { it.copy(cache = it.cache.recordFailure()) }
        } catch (_: InvalidServiceStatusException) {
            mutableState.update { it.copy(cache = it.cache.recordFailure()) }
        }
        val results = functional.map { (service, result) -> service to result.await() }
        for ((service, result) in results) {
            if (result == null) {
                mutableState.update { it.copy(failedFunctional = it.failedFunctional + service) }
                continue
            }
            mutableState.update {
                it.copy(
                    functional = it.functional + (service to result), failedFunctional = it.failedFunctional - service,
                    eventPublisher = if (service == MonitoredService.api) it.eventPublisher.accept(result, now()) else it.eventPublisher,
                )
            }
            if (service == MonitoredService.api) archive.value = state.value.eventPublisher.archive
        }
        scheduleExpiry()
    }

    /** Updates expired labels even while no screen polls. This does no network work. */
    private fun scheduleExpiry() {
        expiry?.cancel()
        expiry = scope.launch {
            while (true) {
                val current = now()
                val next = deadlines().filter { it > current }.minOrNull() ?: return@launch
                delay(Duration.between(current, next).toMillis().coerceIn(1, REFRESH_MILLISECONDS))
                mutableState.update { it.copy(expirations = it.expirations + 1) }
            }
        }
    }

    private fun deadlines(): List<Instant> {
        val value = state.value
        val functional = value.functional.values.flatMap { snapshot ->
            snapshot.features.map { it.validUntil } + listOfNotNull(snapshot.validUntil, snapshot.data?.events?.validUntil)
        }
        return functional + listOfNotNull(value.cache.checkedAt?.plusSeconds(ServiceStatusCache.VALID_SECONDS))
    }

    private suspend fun downloadFunctional(service: MonitoredService): FunctionalStatusSnapshot? {
        val url = if (service == MonitoredService.api) API_STATUS else AUTHENTICATION_STATUS
        return try {
            val response = download(url, FunctionalStatusSnapshot.MAXIMUM_BYTES)
            withContext(Dispatchers.Default) { FunctionalStatusSnapshot.decode(response.body, service) }
        } catch (_: IOException) {
            null
        } catch (_: InvalidServiceStatusException) {
            null
        }
    }

    /** A 200 with JSON, or a 304 when [etag] was sent. */
    private suspend fun download(url: String, maximumBytes: Int, etag: String? = null): HttpResponse {
        val headers = mutableMapOf("Accept" to "application/json")
        if (!etag.isNullOrEmpty()) headers["If-None-Match"] = etag
        val response = withTimeoutOrNull(TIMEOUT_MILLISECONDS) { network.read(HttpRequest(url, headers), maximumBytes) }
        currentCoroutineContext().ensureActive()
        if (response == null) throw InvalidServiceStatusException()
        if (response.statusCode == 304 && !etag.isNullOrEmpty()) return response
        val type = response.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase()
        if (response.statusCode != 200 || type !in jsonTypes) throw InvalidServiceStatusException()
        return response
    }

    private fun usableETag(response: HttpResponse): String? =
        response.header("ETag")?.takeIf { it.isNotEmpty() && it.length <= 512 && '\r' !in it && '\n' !in it }

    private fun stop() {
        val running = request
        request = null
        running?.cancel()
        mutableState.update { it.copy(checking = false) }
    }

    companion object {
        const val PAGE_URL = "https://status.n624.jp/"
        const val ENDPOINT = "https://status.n624.jp/index.json"
        const val REFRESH_MILLISECONDS = 180_000L
        private const val API_STATUS = "https://takupoke-api.n624.jp/status"
        private const val AUTHENTICATION_STATUS = "https://takuma-gakunin.n624.jp/status"
        private const val TIMEOUT_MILLISECONDS = 30_000L
        private val jsonTypes = setOf("application/json", "application/vnd.api+json")
    }
}
