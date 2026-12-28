package jp.n624.takupoke.core.links

import java.io.IOException
import jp.n624.takupoke.core.common.HttpNetwork
import jp.n624.takupoke.core.common.HttpRequest
import jp.n624.takupoke.core.common.HttpResponse
import jp.n624.takupoke.core.common.MemoryDocumentStore
import jp.n624.takupoke.core.common.MemoryPreferences
import jp.n624.takupoke.core.common.PreferenceStore
import jp.n624.takupoke.core.common.write
import jp.n624.takupoke.core.mapping.MappingError
import jp.n624.takupoke.core.mapping.MappingRevisionResult
import jp.n624.takupoke.core.mapping.MappingService
import jp.n624.takupoke.core.syllabus.SyllabusError
import jp.n624.takupoke.core.syllabus.SyllabusModel
import jp.n624.takupoke.core.syllabus.SyllabusService
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive

@OptIn(ExperimentalCoroutinesApi::class)
class LinksModelTests {
    private class FakeNetwork(var answer: (HttpRequest) -> HttpResponse) : HttpNetwork {
        val requests = mutableListOf<HttpRequest>()
        override suspend fun read(request: HttpRequest, maximum: Int): HttpResponse {
            requests += request
            return answer(request)
        }
    }

    private val first = "A".repeat(43)
    private val second = "B".repeat(43)

    private fun body(vararg ids: String, access: LinkAccess? = LinkAccess.public): ByteArray {
        val items = ids.map {
            LinkItem(it, "fictional-category", "架空リンク$it", "https://example.invalid/$it", "sky", true, 0, true, 0, emptyList(), "かくう|$it")
        }
        val category = LinkCategory("fictional-category", "架空カテゴリ", 0, items)
        val payload = LinksPayload(if (access == null) "v1" else "v2", "sha256-" + "a".repeat(64), listOf(category), access)
        return Json.encodeToString(LinksPayload.serializer(), payload).encodeToByteArray()
    }

    private fun list(revision: String, body: ByteArray) =
        HttpResponse(200, mapOf("ETag" to "\"fictional\"", "X-Links-Revision" to revision), body)

    private fun revision(value: String) = HttpResponse(200, mapOf("ETag" to "\"$value\""))

    private val outside = HttpResponse(403, body = """{"error":{"code":"OUTSIDE_SCHOOL_NETWORK"}}""".encodeToByteArray())

    private fun publicOnly(value: String, vararg ids: String) = FakeNetwork { request ->
        when {
            "/campus" in request.url -> outside
            request.url.endsWith("/revision") -> revision(value)
            else -> list(value, body(*ids))
        }
    }

    private fun TestScope.model(
        documents: MemoryDocumentStore, network: HttpNetwork, preferences: PreferenceStore = MemoryPreferences(),
    ) = LinksModel(documents, preferences, backgroundScope, network, StandardTestDispatcher(testScheduler))

    @Test fun downloadIsSavedAndAFailureKeepsIt() = runTest {
        val documents = MemoryDocumentStore()
        val network = publicOnly(first, "a")
        val model = model(documents, network)
        val feed = model.feeds.getValue(LinkAccess.public)
        model.refresh()
        val service = MappingService(FakeNetwork { revision(first) })
        assertEquals(MappingRevisionResult.Available(first), service.checkRevision(null, "v2/links/public/revision"))
        assertEquals(first, feed.current?.revision)
        assertTrue(network.requests.all { "Authorization" !in it.headers })
        val saved = assertNotNull(model.current)
        assertEquals(first, saved.revision)
        assertFalse(model.state.value.updateAvailable)

        // A changed revision, damaged body, missing revision or refusal cannot replace a saved list.
        network.answer = publicOnly(second, "c").answer
        assertFailsWith<MappingError.ChangedDuringDownload> { feed.download(first) }
        network.answer = { list(second, "{}".encodeToByteArray()) }
        assertFailsWith<LinksError> { feed.download(second) }
        network.answer = { HttpResponse(200, mapOf("ETag" to "\"fictional\""), body("c")) }
        assertFailsWith<LinksError> { feed.download(second) }
        network.answer = { HttpResponse(401) }
        assertEquals(LinksError.Code.unavailable, assertFailsWith<LinksError> { feed.download(second) }.code)
        model.refresh(force = true)
        assertEquals(saved, model.current)
        assertEquals(
            "一覧を取得できませんでした。通信状態を確認して再試行してください。 保存済みの一覧を表示しています。", model.state.value.message,
        )

        val reopened = model(documents, network)
        reopened.loadIfNeeded()
        reopened.waitForLoad()
        assertEquals(saved, reopened.current)
    }

    @Test fun refreshReportsAnUpdateAndAsksAgainOnlyAfterTheInterval() = runTest {
        val network = publicOnly(first, "a")
        val model = model(MemoryDocumentStore(), network)
        model.refresh()
        model.refresh()
        assertEquals(2, network.requests.size)
        assertEquals(setOf("public", "campus"), network.requests.map { it.url.substringAfter("/v2/links/") }.toSet())
        assertFalse(model.state.value.failed)
        assertEquals("一覧を更新しました。", model.feeds.getValue(LinkAccess.public).state.value.message)
        network.answer = { HttpResponse(503) }
        model.refresh(force = true)
        assertEquals(4, network.requests.size)
        assertTrue(model.state.value.failed)
    }

    @Test fun searchFollowsTheListAndHiddenLinks() = runTest {
        val network = publicOnly(first, "a", "b")
        val model = model(MemoryDocumentStore(), network)
        model.loadIfNeeded()
        model.waitForLoad()
        assertNull(model.search("a", emptySet()))
        model.refresh(force = true)
        assertNull(model.search("", emptySet()))
        assertEquals(listOf("a", "b"), model.search(LinkSearch.normalize("kakuu"), emptySet())?.map { it.id })
        assertEquals(listOf("b"), model.search(LinkSearch.normalize("カクウ"), setOf("a"))?.map { it.id })
        network.answer = publicOnly(second, "c").answer
        model.refresh(force = true)
        assertEquals(listOf("c"), model.search(LinkSearch.normalize("かくう"), emptySet())?.map { it.id })
    }

    @Test fun retentionDropsTheIndexedListAndDoesNotPublishAnOutstandingSearch() = runTest {
        val network = publicOnly(first, "a")
        val dispatcher = StandardTestDispatcher(testScheduler)
        val model = LinksModel(
            MemoryDocumentStore(), MemoryPreferences(), backgroundScope, network, dispatcher, searchDispatcher = dispatcher,
        )
        model.loadIfNeeded()
        model.waitForLoad()
        model.refresh(force = true)
        assertNotNull(model.search("a", emptySet()))
        assertNotNull(model.current?.searchIndex)
        network.answer = publicOnly(second, "b").answer
        model.refresh(force = true)
        val replacement = assertNotNull(model.current)
        assertNull(replacement.searchIndex)
        val pending = async(start = CoroutineStart.UNDISPATCHED) { model.search("b", emptySet()) }
        model.resetForRetention()
        assertNull(pending.await())
        assertNull(replacement.searchIndex)
        assertNull(model.current)
    }

    @Test fun preferencesAreAppliedAndSurviveRetention() = runTest {
        val network = publicOnly(first, "a", "b")
        val defaults = MemoryPreferences()
        val model = model(MemoryDocumentStore(), network, defaults)
        model.loadIfNeeded()
        model.waitForLoad()
        model.refresh(force = true)
        model.toggleFavorite("a")
        model.toggleFavorite("b")
        model.toggleFavorite("b")
        model.setColor("teal", "a")
        model.setColor("not-a-color", "b")
        val item = assertNotNull(model.current).payload.categories[0].buttons[0]
        assertEquals("teal", model.preferences.value.color(item))
        assertEquals(listOf("a"), model.preferences.value.visibleFavorites(model.current).map { it.id })
        model.hide("a")
        assertTrue(model.preferences.value.visibleFavorites(model.current).isEmpty())
        assertEquals(listOf("b"), model.preferences.value.visibleRecommendations(model.current).map { it.id })

        model.resetForRetention()
        assertNull(model.current)
        val expected = LinkPreferences(setOf("a"), setOf("a"), mapOf("a" to "teal"))
        assertEquals(expected, model.preferences.value.preferences)
        assertEquals(expected, LinkPreferencesStore(defaults).load())
        model.restore("a")
        model.setColor(null, "a")
        assertEquals(LinkPreferences(setOf("a")), LinkPreferencesStore(defaults).load())
    }

    @Test fun corruptPreferencesRemainVisibleAfterRevisionSuccessAndCanBeReloaded() = runTest {
        val damaged = JsonPrimitive("fictional-damaged")
        val defaults = MemoryPreferences(mapOf(LinkPreferencesStore.key to damaged))
        val network = publicOnly(first, "a")
        val model = model(MemoryDocumentStore(), network, defaults)
        model.refresh()
        assertFalse(model.state.value.failed)
        assertFalse(model.preferences.value.ready)
        assertNotNull(model.preferences.value.error)
        model.toggleFavorite("a")
        assertEquals(damaged, defaults.element(LinkPreferencesStore.key))

        defaults.put(LinkPreferencesStore.key, null)
        model.reloadPreferences()
        assertEquals(LinkPreferencesState(), model.preferences.value)
    }

    @Test fun unreadableSavedListIsReportedAndReplacedByADownload() = runTest {
        val documents = MemoryDocumentStore()
        documents.write("links/saved", "fictional-damaged".encodeToByteArray())
        val network = publicOnly(first, "a")
        val model = model(documents, network)
        model.loadIfNeeded()
        model.waitForLoad()
        assertTrue(model.state.value.failed)
        assertEquals("保存済みの一覧を読み込めませんでした。更新を試してください。", model.state.value.message)
        model.refresh(force = true)
        assertFalse(model.state.value.failed)
        assertEquals(1, model.current?.payload?.categories?.size)
    }

    @Test fun syllabusDownloadChecksItsRevisionAndContent() = runTest {
        val json = """{"schemaVersion":2,"schoolId":39,"departments":[]}""".encodeToByteArray()
        fun response(revision: String, body: ByteArray = json, type: String = "application/json; charset=utf-8") =
            HttpResponse(200, mapOf("Content-Type" to type, "X-Syllabus-Revision" to revision), body)

        val network = FakeNetwork { response(first) }
        val model = SyllabusModel(MemoryDocumentStore(), backgroundScope, network, StandardTestDispatcher(testScheduler))
        model.loadIfNeeded()
        model.waitForLoad()
        model.refresh(force = true)
        assertTrue(network.requests.last().url.endsWith("/v2/syllabus"))
        assertNull(network.requests.last().headers["Authorization"])
        val saved = assertNotNull(model.current)

        val failures = listOf(
            response("C".repeat(43)) to SyllabusError.Code.changed,
            response(second, "{}".encodeToByteArray()) to SyllabusError.Code.invalidData,
            response(first, type = "text/html") to SyllabusError.Code.unavailable,
            HttpResponse(403) to SyllabusError.Code.unavailable,
            HttpResponse(500) to SyllabusError.Code.unavailable,
        )
        for ((response, code) in failures) {
            network.answer = { response }
            val error = assertFailsWith<SyllabusError> { SyllabusService(network).download(second) }
            assertEquals(code, error.code)
            network.answer = { if (it.url.endsWith("/revision")) revision(second) else response }
            model.refresh(force = true)
            assertTrue(model.state.value.failed)
            assertEquals(saved, model.current)
        }
        network.answer = { request ->
            assertEquals("\"$first\"", request.headers["If-None-Match"])
            HttpResponse(304, mapOf("ETag" to "\"$first\""))
        }
        assertEquals(MappingRevisionResult.Unchanged, SyllabusService(network).revision(first))
        model.refresh(force = true)
        assertEquals("シラバスの科目データは最新です。", model.state.value.message)
    }

    @Test fun unsupportedPayloadVersionCannotReplaceTheSavedList() = runTest {
        val documents = MemoryDocumentStore()
        val network = publicOnly(first, "a")
        val current = model(documents, network)
        current.loadIfNeeded()
        current.waitForLoad()
        current.refresh(force = true)
        val original = assertNotNull(current.current)
        val later = body("b").decodeToString().replace("\"v2\"", "\"v3\"").encodeToByteArray()
        network.answer = { list(second, later) }
        assertFailsWith<LinksError> { current.feeds.getValue(LinkAccess.public).download(second) }
        network.answer = { if (it.url.endsWith("/revision")) revision(second) else list(second, later) }
        current.refresh(force = true)
        assertTrue(current.state.value.failed)
        assertEquals(original, current.current)
        val reopened = model(documents, network)
        reopened.loadIfNeeded()
        reopened.waitForLoad()
        assertEquals(original, reopened.current)
    }

    @Test fun eachListHasItsOwnRevisionFailuresAndReplacement() = runTest {
        for (access in LinkAccess.entries) {
            val documents = MemoryDocumentStore()
            val network = FakeNetwork { request ->
                assertEquals("GET", request.method)
                assertNull(request.headers["Authorization"])
                val audience = LinkAccess.valueOf(request.url.substringAfterLast('/'))
                list(first, body("shared", audience.name, access = audience))
            }
            val model = model(documents, network)
            model.refresh()
            val feed = model.feeds.getValue(access)
            val other = model.feeds.values.single { it !== feed }
            val saved = assertNotNull(feed.current)
            assertEquals(access, saved.payload.access)
            val ids = listOf("shared", "public", "campus")
            assertEquals(ids, model.search("かくう", emptySet())?.map { it.id })
            ids.forEach(model::toggleFavorite)
            assertEquals(ids, model.preferences.value.visibleFavorites(model.current).map { it.id })
            assertEquals(ids.toSet(), model.preferences.value.visibleRecommendations(model.current).map { it.id }.toSet())
            assertEquals(3, model.preferences.value.visibleRecommendations(model.current).size)
            val path = "https://takupoke-api.n624.jp/v2/links/$access"
            val unchanged = HttpResponse(304, mapOf("ETag" to "\"$first\""))
            network.answer = {
                assertEquals("\"$first\"", it.headers["If-None-Match"])
                assertNull(it.headers["Authorization"])
                assertTrue(it.url.endsWith("/revision"))
                unchanged
            }
            model.refresh(force = true)
            assertTrue(network.requests.any { it.url == "$path/revision" })
            assertFalse(feed.state.value.failed)
            assertEquals(saved, feed.current)
            val unrelated = HttpResponse(403, body = """{"error":{"code":"FICTIONAL"}}""".encodeToByteArray())
            val unexpectedBody = HttpResponse(200, mapOf("ETag" to "\"$first\""), byteArrayOf(1))
            for (answer in listOf(outside, HttpResponse(403), unrelated, unexpectedBody, HttpResponse(503, body = outside.body), null)) {
                network.answer = {
                    if (it.url == "$path/revision") answer ?: throw IOException("offline") else unchanged
                }
                model.refresh(force = true)
                val away = access == LinkAccess.campus && answer === outside
                assertEquals(away, feed.outsideSchoolNetwork)
                assertEquals(!away, feed.state.value.failed)
                assertFalse(other.state.value.failed)
                assertEquals(access == LinkAccess.public, model.state.value.failed)
                assertFalse(model.needsSchoolNetwork)
                assertEquals(saved, feed.current)
                assertEquals(ids, model.search("かくう", emptySet())?.map { it.id })
            }
            network.answer = {
                when (it.url) {
                    "$path/revision" -> revision(second)
                    path -> list(second, body("wrong", access = other.access))
                    else -> unchanged
                }
            }
            model.refresh(force = true)
            assertTrue(feed.state.value.failed)
            assertEquals(saved, feed.current)
            network.answer = {
                when (it.url) {
                    "$path/revision" -> revision(second)
                    path -> list(second, body("replacement", access = access))
                    else -> HttpResponse(503)
                }
            }
            documents.beforeWrite = { if (it == "links/$access/saved") throw IOException("full") }
            model.refresh(force = true)
            assertTrue(feed.state.value.failed)
            assertEquals(saved, feed.current)
            documents.beforeWrite = {}
            model.refresh(force = true)
            assertFalse(feed.state.value.failed)
            assertTrue(other.state.value.failed)
            assertEquals(second, feed.current?.revision)
            assertEquals(first, other.current?.revision)
            val reopened = model(documents, network)
            reopened.loadIfNeeded()
            reopened.waitForLoad()
            assertEquals(model.current, reopened.current)
            assertEquals(second, reopened.feeds.getValue(access).current?.revision)
            assertEquals(first, reopened.feeds.getValue(other.access).current?.revision)
        }
    }

    @Test fun undividedListIsKeptUntilBothReplacementsAreSavedInEitherOrder() = runTest {
        for (initial in LinkAccess.entries) {
            val documents = MemoryDocumentStore()
            val old = LinksResponse.decode(200, body("old", access = null), "\"old\"", null).copy(revision = first)
            documents.write("links/saved", SavedLinks.serializer(), old)
            val network = FakeNetwork {
                if (it.url.endsWith("/$initial")) list(first, body("first", access = initial)) else HttpResponse(503)
            }
            val model = model(documents, network)
            model.refresh()
            assertEquals(listOf("first", "old"), model.search("かくう", emptySet())?.map { it.id })
            assertNotNull(documents.read("links/saved"))
            val reopened = model(documents, network)
            reopened.loadIfNeeded()
            reopened.waitForLoad()
            assertEquals(model.current, reopened.current)
            network.answer = {
                if (it.url.endsWith("/revision")) revision(first)
                else list(second, body("second", access = LinkAccess.valueOf(it.url.substringAfterLast('/'))))
            }
            reopened.refresh()
            assertNull(documents.read("links/saved"))
            assertEquals(setOf("first", "second"), reopened.search("かくう", emptySet())?.map { it.id }?.toSet())
        }
    }

    @Test fun automaticIntervalsAreIndependentAndManualChecksAreImmediate() = runTest {
        var now = 0.0
        val network = publicOnly(first, "a")
        val dispatcher = StandardTestDispatcher(testScheduler)
        val model = LinksModel(MemoryDocumentStore(), MemoryPreferences(), backgroundScope, network, dispatcher, now = { now })
        model.refresh()
        assertTrue(model.needsSchoolNetwork)
        now = 59.999
        model.refresh()
        assertEquals(2, network.requests.size)
        now = 60.0
        network.answer = { HttpResponse(503) }
        model.refresh()
        assertEquals(3, network.requests.size)
        assertTrue(network.requests.last().url.endsWith("/campus"))
        assertTrue(model.campusUnavailable)
        assertFalse(model.state.value.failed)
        now = 119.999
        model.refresh()
        assertEquals(3, network.requests.size)
        now = 120.0
        model.refresh()
        assertEquals(4, network.requests.size)
        now = 299.999
        model.refresh()
        assertEquals(1, network.requests.count { "/public" in it.url })
        now = 300.0
        model.refresh()
        assertEquals(2, network.requests.count { "/public" in it.url })
        model.refresh(force = true)
        assertEquals(3, network.requests.count { "/public" in it.url })
        assertEquals(5, network.requests.count { "/campus" in it.url })
    }

    private fun syllabusResponse() = HttpResponse(
        200, mapOf("Content-Type" to "application/json", "X-Syllabus-Revision" to first),
        """{"schemaVersion":2,"schoolId":39,"departments":[]}""".encodeToByteArray(),
    )

    @Test fun oldSyllabusIsRemovedBeforeAnAutomaticDownloadAndChecksUseBothIntervals() = runTest {
        val documents = MemoryDocumentStore()
        documents.write("syllabus/saved", """{"data":{"schemaVersion":1}}""".encodeToByteArray())
        documents.write("syllabus/revision-check", byteArrayOf(1))
        var now = 0.0
        val network = FakeNetwork {
            assertTrue(it.url.endsWith("/v2/syllabus"))
            assertNull(it.headers["Authorization"])
            assertNull(documents.read("syllabus/saved"))
            assertNull(documents.read("syllabus/revision-check"))
            syllabusResponse()
        }
        val model = SyllabusModel(documents, backgroundScope, network, StandardTestDispatcher(testScheduler), now = { now })
        model.refresh()
        val saved = assertNotNull(model.current)
        now = 299.999
        model.refresh()
        assertEquals(1, network.requests.size)
        network.answer = {
            assertTrue(it.url.endsWith("/v2/syllabus/revision"))
            assertNull(it.headers["Authorization"])
            assertEquals("\"$first\"", it.headers["If-None-Match"])
            HttpResponse(503)
        }
        now = 300.0
        model.refresh()
        assertTrue(model.state.value.failed)
        now = 359.999
        model.refresh()
        assertEquals(2, network.requests.size)
        now = 360.0
        model.refresh()
        assertEquals(3, network.requests.size)
        assertEquals(saved, model.current)
        network.answer = { HttpResponse(304, mapOf("ETag" to "\"$first\"")) }
        model.refresh(force = true)
        assertEquals(4, network.requests.size)
        assertFalse(model.state.value.failed)
    }

    @Test fun latePublicResponsesCannotRestoreDataAfterRetention() = runTest {
        val documents = MemoryDocumentStore()
        val release = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        var requests = 0
        val network = object : HttpNetwork {
            override suspend fun read(request: HttpRequest, maximum: Int): HttpResponse {
                if (++requests == 3) started.complete(Unit)
                withContext(NonCancellable) { release.await() }
                if (request.url.endsWith("/syllabus")) return syllabusResponse()
                return list(first, body("a", access = LinkAccess.valueOf(request.url.substringAfterLast('/'))))
            }
        }
        val links = model(documents, network)
        val syllabus = SyllabusModel(documents, backgroundScope, network, StandardTestDispatcher(testScheduler))
        val pending = listOf(async { links.refresh() }, async { syllabus.refresh() })
        started.await()
        links.resetForRetention()
        syllabus.resetForRetention()
        documents.removeAll("")
        links.resumeAfterRetention()
        syllabus.resumeAfterRetention()
        release.complete(Unit)
        pending.forEach { it.await() }
        testScheduler.runCurrent()
        assertTrue(documents.keys("").isEmpty())
        assertNull(links.current)
        assertNull(syllabus.current)
        assertFalse(links.state.value.failed)
        assertFalse(syllabus.state.value.failed)
    }
}
