package jp.n624.takupoke.core.status

import java.io.IOException
import java.time.Instant
import jp.n624.takupoke.core.common.HttpNetwork
import jp.n624.takupoke.core.common.HttpRequest
import jp.n624.takupoke.core.common.HttpResponse
import jp.n624.takupoke.core.common.MemoryPreferences
import jp.n624.takupoke.core.status.StatusPresentation.Tone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

class ServiceStatusModelTest {
    private val page = """
        {"data":{"id":"267223","type":"status_page",
          "relationships":{"resources":{"data":[{"id":"9028864","type":"status_page_resource"}]}}},
         "included":[{"id":"9028864","type":"status_page_resource",
          "attributes":{"resource_type":"Monitor","status":"operational"}}]}
    """.encodeToByteArray()
    private val json = mapOf("Content-Type" to "application/json; charset=utf-8", "ETag" to "\"fictional\"")
    private var now = Instant.parse("2032-04-01T00:00:01Z")

    private class FakeNetwork(var answer: suspend (HttpRequest) -> HttpResponse) : HttpNetwork {
        val requests = mutableListOf<HttpRequest>()
        override suspend fun read(request: HttpRequest, maximum: Int): HttpResponse {
            requests += request
            return answer(request)
        }
    }

    private fun answer(request: HttpRequest): HttpResponse = when {
        "takupoke-api" in request.url -> HttpResponse(200, json, functionalStatus())
        "gakunin" in request.url -> throw IOException("offline")
        "If-None-Match" in request.headers -> HttpResponse(304)
        else -> HttpResponse(200, json, page)
    }

    /** Runs with a model on one thread; the model's timers end with the test. */
    private fun withModel(
        network: FakeNetwork, preferences: MemoryPreferences = MemoryPreferences(), test: suspend CoroutineScope.(ServiceStatusModel) -> Unit,
    ) = runBlocking {
        val scope = CoroutineScope(coroutineContext + Job())
        try {
            withTimeout(20_000) { test(ServiceStatusModel(network, preferences, scope) { now }) }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun checksOnlyWhileObservedAndKeepsPartsApart() {
        val network = FakeNetwork(::answer)
        val preferences = MemoryPreferences()
        withModel(network, preferences) { model ->
            model.refresh()
            assertTrue(network.requests.isEmpty())
            model.beginObserving("screen")
            model.refresh()
            assertEquals(3, network.requests.size)
            val state = model.state.value
            assertFalse(state.checking)
            assertEquals(Tone.good, state.cache.presentation(MonitoredService.api, now).tone)
            assertEquals(Tone.good, state.featureStatus("events", MonitoredService.api, now).tone)
            assertEquals(setOf(MonitoredService.authentication), state.failedFunctional)
            assertNotNull(state.onlineEventVersion(2032, "v2", now))

            now = now.plusSeconds(170)
            model.refresh()
            assertEquals("\"fictional\"", network.requests.last { "index.json" in it.url }.headers["If-None-Match"])
            assertEquals(now, model.state.value.cache.checkedAt)

            network.answer = { throw IOException("offline") }
            model.refresh()
            val failed = model.state.value
            assertTrue(failed.cache.failed)
            assertEquals(Tone.unknown, failed.cache.presentation(MonitoredService.api, now).tone)
            assertNotNull(failed.cache.retained[MonitoredService.api])
            assertEquals(Tone.unknown, failed.featureStatus("events", MonitoredService.api, now).tone)
            assertNull(failed.onlineEventVersion(2032, "v2", now))
            assertNotNull(failed.recordedEventVersion(2032, "v2", now), "A check that succeeded stays recorded")
            model.endObserving("screen")
        }
        withModel(network, preferences) { model ->
            assertNotNull(model.state.value.recordedEventVersion(2032, "v2", now), "The record survives a relaunch")
        }
    }

    @Test
    fun unsafeValidatorsAreDroppedAndWeakAsciiValidatorsSurvive() {
        for (tag in listOf("\"版1\"", "\"bad\u0000\"", "\"bad\u007f\"", "W/\"valid\"")) {
            val network = FakeNetwork { request ->
                if (request.url == ServiceStatusModel.ENDPOINT) HttpResponse(200, json + ("ETag" to tag), page)
                else answer(request)
            }
            withModel(network) { model ->
                model.beginObserving("screen")
                model.refresh()
                model.refresh()
                val sent = network.requests.last { it.url == ServiceStatusModel.ENDPOINT }.headers["If-None-Match"]
                assertEquals(tag.takeIf { it.startsWith("W/") }, sent)
                assertFalse(model.state.value.cache.failed)
                model.endObserving("screen")
            }
        }
    }

    @Test
    fun wrongTypesAndUnrequestedNotModifiedAreFailures() {
        val html = mapOf("Content-Type" to "text/html")
        for (response in listOf(HttpResponse(200, html, page), HttpResponse(304), HttpResponse(503))) {
            withModel(FakeNetwork { response }) { model ->
                model.beginObserving("screen")
                model.refresh()
                assertTrue(model.state.value.cache.failed)
                assertNull(model.state.value.cache.snapshot)
                model.endObserving("screen")
            }
        }
    }

    @Test
    fun theLastObserverLeavingStopsTheRequestWithoutRecordingAFailure() {
        val started = CompletableDeferred<Unit>()
        val network = FakeNetwork {
            started.complete(Unit)
            awaitCancellation()
        }
        withModel(network) { model ->
            model.beginObserving("first")
            model.beginObserving("second")
            val caller = launch { model.refresh() }
            started.await()
            model.endObserving("first")
            yield()
            assertTrue(model.state.value.checking)
            model.endObserving("second")
            caller.join()
            assertFalse(model.state.value.checking)
            assertFalse(model.state.value.cache.failed)
        }
    }
}
