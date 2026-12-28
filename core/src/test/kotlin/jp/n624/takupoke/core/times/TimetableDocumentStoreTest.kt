package jp.n624.takupoke.core.times

import java.io.IOException
import jp.n624.takupoke.core.common.DocumentStore
import jp.n624.takupoke.core.common.HttpResponse
import jp.n624.takupoke.core.common.MemoryDocumentStore
import jp.n624.takupoke.core.common.MemoryPreferences
import jp.n624.takupoke.core.links.LinkAccess
import jp.n624.takupoke.core.links.LinksError
import jp.n624.takupoke.core.links.LinksModel
import jp.n624.takupoke.core.mapping.MappingError
import jp.n624.takupoke.core.mapping.StubNetwork
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json

class TimetableDocumentStoreTest {
    private val revision = "T".repeat(43)
    private val damaged = "{".encodeToByteArray()
    private val periods = (1..8).map { TimetableTimes.Period(it, "${10 + it}:00", "${10 + it}:40") }
    private val times = TimetableTimes(1, listOf(TimetableTimes.Day("2032-04-05", periods)))
    private val success = HttpResponse(
        200, mapOf("Content-Type" to "application/json", "X-Timetable-Times-Revision" to revision),
        Json.encodeToString(TimetableTimes.serializer(), times).encodeToByteArray(),
    )
    private val network = StubNetwork { success }

    private suspend fun TestScope.open(store: DocumentStore): TimetableTimesModel {
        val model = TimetableTimesModel(store, backgroundScope, network, storage = StandardTestDispatcher(testScheduler))
        model.loadIfNeeded()
        model.waitForLoad()
        return model
    }

    @Test
    fun failedTimeDownloadPreservesUnreadableDataUntilAValidatedReplacement() = runTest {
        val store = MemoryDocumentStore()
        store.write("times/saved", damaged)
        val model = open(store)
        val warning = assertNotNull(model.storedReadWarning)
        assertNull(model.state.value.current)
        network.answer = { HttpResponse(503) }
        val error = assertFailsWith<TimetableTimesError.Unavailable> { model.download("test", revision, network) }
        model.report(error)
        assertTrue(model.state.value.failed)
        assertTrue(warning in assertNotNull(model.state.value.message))
        assertContentEquals(damaged, store.read("times/saved"))
        network.answer = { success }
        model.download("test", revision, network)
        val saved = assertNotNull(model.state.value.current)
        assertEquals(times, saved.data)
        assertEquals(revision, saved.revision)
        assertNull(model.storedReadWarning)
        assertFalse(model.state.value.failed)
        val reopened = open(store)
        assertEquals(saved, reopened.state.value.current)
        assertNull(reopened.storedReadWarning)
    }

    @Test
    fun unavailableStorageAndFailedWritesNeverPublishAnUnsavedClock() = runTest {
        for (readable in listOf(false, true)) {
            val store = object : DocumentStore by MemoryDocumentStore() {
                override fun read(key: String): ByteArray? = if (readable) null else throw IOException()
                override fun write(key: String, value: ByteArray): Unit = throw IOException()
            }
            val model = open(store)
            assertEquals(readable, model.state.value.ready)
            val error = assertFailsWith<TimetableTimesError.Storage> { model.download("test", revision, network) }
            model.report(error)
            assertTrue(model.state.value.failed)
            assertNull(model.state.value.current)
            assertNull(model.state.value.revisionConfirmation)
            assertEquals(if (readable) 1 else 0, network.requests.size)
        }
    }

    @Test
    fun failedLinkCheckPreservesWarningAndDistinguishesResponseErrors() = runTest {
        val store = MemoryDocumentStore()
        store.write("links/public/saved", damaged)
        val model = LinksModel(store, MemoryPreferences(), backgroundScope, network, StandardTestDispatcher(testScheduler))
        model.loadIfNeeded()
        model.waitForLoad()
        val feed = model.feeds.getValue(LinkAccess.public)
        val warning = assertNotNull(feed.storedReadWarning)
        network.answer = { HttpResponse(503) }
        model.refresh()
        assertTrue(model.state.value.failed)
        assertTrue(warning in assertNotNull(model.state.value.message))
        suspend fun download() = feed.download(revision)
        assertEquals(LinksError.Code.unavailable, assertFailsWith<LinksError> { download() }.code)
        network.answer = { HttpResponse(200, mapOf("X-Links-Revision" to "bad")) }
        assertEquals(LinksError.Code.invalidResponse, assertFailsWith<LinksError> { download() }.code)
        network.answer = { HttpResponse(200, mapOf("X-Links-Revision" to "U".repeat(43))) }
        assertFailsWith<MappingError.ChangedDuringDownload> { download() }
        assertNull(model.current)
        assertContentEquals(damaged, store.read("links/public/saved"))
    }
}
