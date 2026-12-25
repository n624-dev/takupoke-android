package jp.n624.takupoke.core.events

import jp.n624.takupoke.core.common.HttpNetwork
import jp.n624.takupoke.core.common.HttpRequest
import jp.n624.takupoke.core.common.HttpResponse
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Answers the two event requests with made-up data; anything else is counted and refused. */
internal class SourceStatusScenario : HttpNetwork {
    private val counts = mutableMapOf<String, Int>()
    private var gate = CompletableDeferred<Unit>()
    val bodyValidators = mutableListOf<String?>()
    var holdStatus = false
    var holdBody = false
    var statusHTTP = 200
    var bodyHTTP = 200
    var bypassNotModified = false
    var updated = false
    var oldStatusVersion = false
    var checking = false
    var stale = false
    var sourceDifference = false
    var ended = false
    var successAt = "2032-05-01T03:04:05.842Z"
    var nextAttemptAt = "2032-05-02T03:04:05.842Z"
    var unexpected = 0
        private set

    fun bodies(year: Int) = counts["/events/$year"] ?: 0
    fun statuses(year: Int) = counts["/events/source-status/$year"] ?: 0

    fun release() {
        val held = gate
        gate = CompletableDeferred()
        held.complete(Unit)
    }

    override suspend fun read(request: HttpRequest, maximum: Int): HttpResponse {
        val match = address.matchEntire(request.url)
        if (match == null || request.method != "GET") {
            unexpected++
            throw IOException("Unexpected request")
        }
        val status = match.groupValues[1].isNotEmpty()
        val year = match.groupValues[2].toInt()
        val format = if (match.groupValues[3].isEmpty()) "v1" else "v2"
        val key = (if (status) "/events/source-status/" else "/events/") + year
        counts[key] = (counts[key] ?: 0) + 1
        val etag = request.headers["If-None-Match"]
        if (!status) bodyValidators += etag
        if (if (status) holdStatus else holdBody) gate.await()
        return if (status) statusReply(year, format) else bodyReply(year, format, etag)
    }

    private fun bodyReply(year: Int, format: String, etag: String?): HttpResponse {
        val data = events(year, updated, format)
        val tag = "W/\"" + hash(data) + "\""
        val headers = mapOf("ETag" to tag)
        return when {
            bodyHTTP != 200 -> HttpResponse(bodyHTTP, headers)
            !bypassNotModified && etag == tag -> HttpResponse(304, headers)
            else -> HttpResponse(200, headers, data)
        }
    }

    private fun statusReply(year: Int, format: String): HttpResponse {
        if (statusHTTP != 200) return HttpResponse(statusHTTP)
        val state = if (ended) "unknown" else if (sourceDifference) "source_differs" else "matched"
        val body = buildJsonObject {
            put("version", "v1")
            put("schoolYear", year)
            put("dataVersion", "sha256-" + hash(events(year, updated && !oldStatusVersion, format)))
            put("adoptedSourcePdfSha256", "a".repeat(64))
            put("status", state)
            put("lastSuccessfulStatus", state.takeUnless { ended })
            put("lastSuccessAt", successAt.takeUnless { ended })
            put("lastAttemptAt", successAt.takeUnless { ended })
            put("nextAttemptAt", nextAttemptAt.takeUnless { ended })
            put("checking", checking)
            put("stale", stale || ended)
            if (ended) put("sourceUrl", JsonNull)
        }
        return HttpResponse(200, body = EventsJson.encode(body))
    }

    companion object {
        const val endpoint = "https://source.example.invalid/events"
        private val address =
            Regex("https://source\\.example\\.invalid/events(/source-status)?\\?schoolYear=(2032|2033)(&format=v2)?")

        /** Fixed bytes: dataVersion must hash these, not a payload that was encoded again. */
        fun events(year: Int, updated: Boolean = false, format: String = "v1"): ByteArray {
            val dates = "\"startDate\":\"$year-04-01\",\"endDate\":\"$year-04-01\""
            val fields = if (format == "v2") "\"eventId\":\"stable-fixture\",\"ranges\":[{$dates}]" else dates
            val title = if (updated) "架空更新行事" else "架空保存行事"
            return ("{\"version\":\"$format\",\"schoolYear\":$year,\"sourcePdfSha256\":\"${"a".repeat(64)}\"," +
                "\"events\":[{$fields,\"title\":\"$title\",\"tag\":\"行事\"}]}").encodeToByteArray()
        }

        fun hash(data: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
    }
}

/** A wait that ends only when the test says so. */
internal class ManualClock {
    val pending = mutableListOf<Pair<Duration, CompletableDeferred<Unit>>>()
    var scheduled = 0
        private set

    suspend fun wait(duration: Duration) {
        val entry = duration to CompletableDeferred<Unit>()
        pending += entry
        scheduled++
        try {
            entry.second.await()
        } finally {
            pending -= entry
        }
    }

    fun advance() {
        pending.firstOrNull()?.second?.complete(Unit)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class SchoolEventsFixture(
    private val test: TestScope, val root: Path,
    private val dispatcher: TestDispatcher = StandardTestDispatcher(test.testScheduler),
) {
    val network = SourceStatusScenario()
    var now: Instant = Instant.parse("2032-05-01T03:04:05.842Z")
    val store = SchoolEventsStore(root.resolve(SchoolEventsStore.directoryName))
    var model: SchoolEventsModel

    init {
        for (year in listOf(2032, 2033)) {
            val data = SourceStatusScenario.events(year)
            store.save(SchoolEventsPayload.decode(data, year), apiETag = "W/\"" + SourceStatusScenario.hash(data) + "\"")
        }
        model = loaded()
    }

    fun loaded(
        expiry: ManualClock = ManualClock(), retry: ManualClock = ManualClock(),
        format: SchoolEventsFormat = SchoolEventsFormat.v1,
    ): SchoolEventsModel {
        val model = SchoolEventsModel(
            root, network, CoroutineScope(test.backgroundScope.coroutineContext + dispatcher), SourceStatusScenario.endpoint, format,
            // File work always runs apart from the main thread; the unconfined dispatcher cannot limit parallelism.
            io = StandardTestDispatcher(test.testScheduler), now = { now }, waitForSourceExpiry = expiry::wait, waitForSourceRetry = retry::wait,
        )
        model.loadIfNeeded()
        settle()
        assertTrue(model.ready)
        return model
    }

    /** Runs everything that does not wait for time or for a held answer. */
    fun settle() = test.runCurrent()

    fun advanceTime(seconds: Long) {
        now = now.plusSeconds(seconds)
    }

    /** Null when no check was due. */
    suspend fun check(year: Int, force: Boolean = false): Boolean? {
        val result = model.checkSource(year, force) ?: return null
        settle()
        assertTrue(result.isCompleted)
        return result.await()
    }

    fun fetch(year: Int) {
        model.fetch(year)
        settle()
        assertFalse(model.busy)
    }

    fun title(year: Int): String? = model.saved[year]?.payload?.events?.first()?.title

    fun presentation(year: Int = 2032): SchoolEventsSourcePresentation = requireNotNull(model.sourcePresentation(year))

    fun assertRetryPending(clock: ManualClock) {
        settle()
        assertEquals(listOf(Duration.ofSeconds(60)), clock.pending.map { it.first })
    }

    fun finishRetry(clock: ManualClock) {
        assertRetryPending(clock)
        advanceTime(60)
        clock.advance()
        settle()
    }
}
