package jp.n624.takupoke.core.links

import jp.n624.takupoke.core.common.HttpNetwork
import jp.n624.takupoke.core.common.HttpRequest
import jp.n624.takupoke.core.common.HttpResponse
import jp.n624.takupoke.core.common.MemoryDocumentStore
import jp.n624.takupoke.core.common.MemoryPreferences
import jp.n624.takupoke.core.common.PreferenceStore
import jp.n624.takupoke.core.mapping.MappingError
import jp.n624.takupoke.core.mapping.MappingRevisionResult
import jp.n624.takupoke.core.syllabus.SyllabusError
import jp.n624.takupoke.core.syllabus.SyllabusModel
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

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

    private fun body(vararg ids: String): ByteArray {
        val items = ids.map {
            LinkItem(it, "fictional-category", "架空リンク$it", "https://example.invalid/$it", "sky", true, 0, true, 0, emptyList(), "かくう|$it")
        }
        val category = LinkCategory("fictional-category", "架空カテゴリ", 0, items)
        val payload = LinksPayload("v1", "sha256-" + "a".repeat(64), listOf(category))
        return Json.encodeToString(LinksPayload.serializer(), payload).encodeToByteArray()
    }

    private fun list(revision: String, body: ByteArray) =
        HttpResponse(200, mapOf("ETag" to "\"fictional\"", "X-Links-Revision" to revision), body)

    private fun revision(value: String) = HttpResponse(200, mapOf("ETag" to "\"$value\""))

    private fun TestScope.model(
        documents: MemoryDocumentStore, network: HttpNetwork, preferences: PreferenceStore = MemoryPreferences(),
    ) = LinksModel(documents, preferences, backgroundScope, network, StandardTestDispatcher(testScheduler))

    @Test fun downloadIsSavedAndAFailureKeepsIt() = runTest {
        val documents = MemoryDocumentStore()
        val network = FakeNetwork { revision(first) }
        val model = model(documents, network)
        assertEquals(MappingRevisionResult.Available(first), model.revision())
        assertTrue(model.state.value.updateAvailable)

        network.answer = { list(first, body("a", "b")) }
        model.download("fictional-token", first, network)
        assertEquals("Bearer fictional-token", network.requests.last().headers["Authorization"])
        val saved = assertNotNull(model.current)
        assertEquals(first, saved.revision)
        assertFalse(model.state.value.updateAvailable)

        // Another revision, a damaged body, a missing revision or a refused token must not replace the list.
        network.answer = { list(second, body("c")) }
        assertFailsWith<MappingError.ChangedDuringDownload> { model.download("fictional-token", first, network) }
        network.answer = { list(second, "{}".encodeToByteArray()) }
        assertFailsWith<LinksError> { model.download("fictional-token", second, network) }
        network.answer = { HttpResponse(200, mapOf("ETag" to "\"fictional\""), body("c")) }
        assertFailsWith<LinksError> { model.download("fictional-token", second, network) }
        network.answer = { HttpResponse(401) }
        assertFailsWith<MappingError.Authentication> { model.download("fictional-token", second, network) }
        model.report(LinksError(LinksError.Code.unavailable))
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
        val network = FakeNetwork { revision(first) }
        val model = model(MemoryDocumentStore(), network)
        model.refresh()
        model.refresh()
        assertEquals(1, network.requests.size)
        assertTrue(network.requests[0].url.endsWith("/links-revision"))
        assertFalse(model.state.value.failed)
        assertTrue(assertNotNull(model.state.value.message).startsWith("認証して一覧を取得してください。"))
        network.answer = { HttpResponse(503) }
        model.refresh(force = true)
        assertEquals(2, network.requests.size)
        assertTrue(model.state.value.failed)
    }

    @Test fun searchFollowsTheListAndHiddenLinks() = runTest {
        val network = FakeNetwork { list(first, body("a", "b")) }
        val model = model(MemoryDocumentStore(), network)
        model.loadIfNeeded()
        model.waitForLoad()
        assertNull(model.search("a", emptySet()))
        model.download("fictional-token", first, network)
        assertNull(model.search("", emptySet()))
        assertEquals(listOf("a", "b"), model.search(LinkSearch.normalize("kakuu"), emptySet())?.map { it.id })
        assertEquals(listOf("b"), model.search(LinkSearch.normalize("カクウ"), setOf("a"))?.map { it.id })
        network.answer = { list(second, body("c")) }
        model.download("fictional-token", second, network)
        assertEquals(listOf("c"), model.search(LinkSearch.normalize("かくう"), emptySet())?.map { it.id })
    }

    @Test fun retentionDropsTheIndexedListAndDoesNotPublishAnOutstandingSearch() = runTest {
        val network = FakeNetwork { list(first, body("a")) }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val model = LinksModel(
            MemoryDocumentStore(), MemoryPreferences(), backgroundScope, network, dispatcher, searchDispatcher = dispatcher,
        )
        model.loadIfNeeded()
        model.waitForLoad()
        model.download("fictional-token", first, network)
        assertNotNull(model.search("a", emptySet()))
        assertNotNull(model.current?.searchIndex)
        network.answer = { list(second, body("b")) }
        model.download("fictional-token", second, network)
        val replacement = assertNotNull(model.current)
        assertNull(replacement.searchIndex)
        val pending = async(start = CoroutineStart.UNDISPATCHED) { model.search("b", emptySet()) }
        model.resetForRetention()
        assertNull(pending.await())
        assertNull(replacement.searchIndex)
        assertNull(model.current)
    }

    @Test fun preferencesAreAppliedAndSurviveRetention() = runTest {
        val network = FakeNetwork { list(first, body("a", "b")) }
        val defaults = MemoryPreferences()
        val model = model(MemoryDocumentStore(), network, defaults)
        model.loadIfNeeded()
        model.waitForLoad()
        model.download("fictional-token", first, network)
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
        val network = FakeNetwork { revision(first) }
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
        val network = FakeNetwork { list(first, body("a")) }
        val model = model(documents, network)
        model.loadIfNeeded()
        model.waitForLoad()
        assertTrue(model.state.value.failed)
        assertEquals("保存済みの一覧を読み込めませんでした。更新を試してください。", model.state.value.message)
        model.download("fictional-token", first, network)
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
        model.download("fictional-token", first, network)
        assertTrue(network.requests.last().url.endsWith("/syllabus"))
        val saved = assertNotNull(model.current)

        val failures = listOf(
            response(second) to SyllabusError.Code.changed,
            response(first, "{}".encodeToByteArray()) to SyllabusError.Code.invalidData,
            response(first, type = "text/html") to SyllabusError.Code.unavailable,
            HttpResponse(403) to SyllabusError.Code.authentication,
            HttpResponse(500) to SyllabusError.Code.unavailable,
        )
        for ((response, code) in failures) {
            network.answer = { response }
            val error = assertFailsWith<SyllabusError> { model.download("fictional-token", first, network) }
            assertEquals(code, error.code)
            assertEquals(saved, model.current)
        }
        network.answer = { request ->
            assertEquals("\"$first\"", request.headers["If-None-Match"])
            HttpResponse(304, mapOf("ETag" to "\"$first\""))
        }
        assertEquals(MappingRevisionResult.Unchanged, model.revision())
        assertEquals("シラバスの科目データは最新です。", model.state.value.message)
    }

    @Test fun unsupportedPayloadVersionCannotReplaceTheSavedList() = runTest {
        val documents = MemoryDocumentStore()
        val network = FakeNetwork { list(first, body("a")) }
        val current = model(documents, network)
        current.loadIfNeeded()
        current.waitForLoad()
        current.download("fictional-token", first, network)
        val original = assertNotNull(current.current)
        val later = body("b").decodeToString().replace("\"v1\"", "\"v2\"").encodeToByteArray()
        network.answer = { list(second, later) }
        assertFailsWith<LinksError> { current.download("fictional-token", second, network) }
        assertEquals(original, current.current)
        val reopened = model(documents, network)
        reopened.loadIfNeeded()
        reopened.waitForLoad()
        assertEquals(original, reopened.current)
    }
}
