package jp.n624.takupoke.core.mapping

import jp.n624.takupoke.core.common.BoundedHTTPResponse
import jp.n624.takupoke.core.common.HttpResponse
import jp.n624.takupoke.core.common.MemoryDocumentStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class MappingModelTest {
    private val documents = MemoryDocumentStore()
    private var body = mappingPackage()
    private var unavailable = false
    private val network = StubNetwork { request ->
        when {
            unavailable -> HttpResponse(503)
            request.path == "/mapping-revision" -> HttpResponse(200, mapOf("ETag" to "\"$fictionalRevision\""))
            request.headers["Authorization"] != "Bearer synthetic-token" -> HttpResponse(401)
            else -> HttpResponse(
                200,
                mapOf(
                    "Content-Type" to "application/zip", "X-Mapping-Version" to "v1",
                    "X-Mapping-Revision" to fictionalRevision, "ETag" to "\"zip\"",
                ),
                body,
            )
        }
    }

    private fun TestScope.model() =
        MappingModel(documents, backgroundScope, network, "https://mapping.example.test", StandardTestDispatcher(testScheduler))

    private suspend fun MappingModel.loaded() = also {
        it.loadIfNeeded()
        it.waitForLoad()
    }

    @Test fun unreadableSavedDataIsReplacedOnlyByAValidatedDownload() = runTest {
        val damaged = "{fictional corrupt mapping".encodeToByteArray()
        documents.write("mapping/saved", damaged)
        val model = model().loaded()
        assertTrue(model.state.value.ready && model.state.value.failed)
        val warning = assertNotNull(model.state.value.message)

        unavailable = true
        assertFails { model.revision() }
        unavailable = false
        assertEquals(MappingRevisionResult.Available(fictionalRevision), model.revision())
        assertTrue(model.state.value.failed && model.state.value.updateAvailable)
        assertEquals(warning, model.state.value.message)

        val error = assertFails { model.download("invalid-token", fictionalRevision, network) }
        model.report(error)
        assertTrue(assertNotNull(model.state.value.message).startsWith(warning + "\n"))
        body = "fictional invalid archive".encodeToByteArray()
        assertFails { model.download("synthetic-token", fictionalRevision, network) }
        body = mappingPackage()
        documents.beforeWrite = { error("fictional failure") }
        assertFails { model.download("synthetic-token", fictionalRevision, network) }
        documents.beforeWrite = {}
        assertContentEquals(damaged, documents.read("mapping/saved"))
        assertNull(model.current)

        model.download("synthetic-token", fictionalRevision, network)
        assertFalse(model.state.value.failed)
        val reopened = model().loaded()
        assertFalse(reopened.state.value.failed)
        assertEquals(assertNotNull(model.current), reopened.current)
        assertEquals(DistributedRevisionConfirmation.Outcome.adopted, reopened.state.value.revisionConfirmation?.outcome)
    }

    @Test fun startupCheckFailureHasOneTextForEveryCause() = runTest {
        val model = model().loaded()
        network.answer = { throw BoundedHTTPResponse.Failure.DeadlineExceeded() }
        model.checkAtStartup()
        runCurrent()
        assertEquals("名称データの更新を確認できませんでした。", model.state.value.message)
        assertTrue(model.state.value.failed)
    }

    @Test fun resetDuringLoadDiscardsTheSnapshotAndBlocksLateReadsUntilResumed() = runTest {
        val model = model()
        model.loadIfNeeded()
        model.resetForRetention()
        model.loadIfNeeded()
        runCurrent()
        assertFalse(model.state.value.ready)
        model.resumeAfterRetention()
        assertTrue(model.loaded().state.value.ready)
    }

    @Test fun invalidReplacementsKeepTheInstalledRulesAndBytes() = runTest {
        val model = model().loaded()
        model.download("synthetic-token", fictionalRevision, network)
        val saved = assertNotNull(model.current)
        val bytes = assertNotNull(documents.read("mapping/saved"))
        for (invalid in listOf(mappingPackage(corruptDigest = true), mappingPackage(extraEntry = true))) {
            body = invalid
            assertFails { model.download("synthetic-token", fictionalRevision, network) }
            assertEquals(saved, model.current)
            assertContentEquals(bytes, documents.read("mapping/saved"))
            assertEquals(saved, model().loaded().current)
        }
    }
}
