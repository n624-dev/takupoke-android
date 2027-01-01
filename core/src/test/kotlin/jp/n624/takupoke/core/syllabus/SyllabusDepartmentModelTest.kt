package jp.n624.takupoke.core.syllabus

import jp.n624.takupoke.core.common.HttpNetwork
import jp.n624.takupoke.core.common.HttpRequest
import jp.n624.takupoke.core.common.HttpResponse
import jp.n624.takupoke.core.common.MemoryDocumentStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val SAVED = "syllabus/department/saved"

@OptIn(ExperimentalCoroutinesApi::class)
class SyllabusDepartmentModelTest {
    private class Published(val revision: String, val year: String?, val body: ByteArray)

    private class Server : HttpNetwork {
        val published = mutableMapOf<String, Published>()
        val requests = mutableListOf<String>()
        var status = 200

        /** Holds back the answer to this path until it is completed. */
        var held: Pair<String, CompletableDeferred<Unit>>? = null

        fun publish(id: String, letter: String, name: String, year: Int = 2032, announced: String? = "$year", department: String = id) {
            val data = departmentData(departmentSubject("F001", name), department = department, year = year)
            val body = Json.encodeToString(SyllabusDepartmentData.serializer(), data).encodeToByteArray()
            published[id] = Published(letter.repeat(43), announced, body)
        }

        fun take() = requests.toList().also { requests.clear() }

        override suspend fun read(request: HttpRequest, maximum: Int): HttpResponse {
            assertNull(request.headers["Authorization"])
            val path = request.url.substringAfter("/v3/syllabus/", "")
            assertTrue(path.isNotEmpty(), request.url)
            requests += path
            val found = published[path.substringBefore('/')]
            val code = status
            held?.takeIf { it.first == path }?.let { (_, gate) ->
                held = null
                gate.await()
            }
            if (code != 200) return HttpResponse(code)
            if (found == null) return HttpResponse(404)
            val year = listOfNotNull(found.year?.let { "X-Syllabus-Year" to it }).toMap()
            if (path.endsWith("/revision")) {
                assertEquals(0, maximum)
                val tag = "\"${found.revision}\""
                return HttpResponse(if (request.headers["If-None-Match"] == tag) 304 else 200, year + ("ETag" to tag))
            }
            assertEquals(4 * 1024 * 1024, maximum)
            return HttpResponse(
                200, year + mapOf("Content-Type" to "application/json; charset=utf-8", "X-Syllabus-Revision" to found.revision), found.body,
            )
        }
    }

    private class Fixture(test: TestScope) {
        val documents = MemoryDocumentStore()
        val server = Server()
        var clock = 1000.0
        var className = "3_IT"
        var setting = ""
        var today: LocalDate = LocalDate.of(2032, 6, 1)
        private val scope = test.backgroundScope
        private val dispatcher = StandardTestDispatcher(test.testScheduler)

        fun syllabusScope() = SyllabusScope.of(className, emptyList(), setting, today)
        fun open() = SyllabusDepartmentModel(documents, scope, server, dispatcher, now = { clock }) { syllabusScope() }
        fun name(model: SyllabusDepartmentModel) = model.library(syllabusScope())?.entries?.single()?.subject?.name
    }

    private fun TestScope.runUntilHeld(server: Server) {
        repeat(100) { runCurrent() }
        assertNull(server.held, "The request did not start")
    }

    private fun test(block: suspend TestScope.(Fixture) -> Unit) = runTest { block(Fixture(this)) }

    @Test fun onlyAChangedRevisionIsDownloadedAndTheDataWorksOffline() = test { fixture ->
        val server = fixture.server
        server.publish("51", "A", "架空科目A")
        val model = fixture.open()
        model.refresh()
        assertEquals("架空科目A", fixture.name(model))
        assertEquals(listOf("51/revision", "51"), server.take())
        assertTrue(model.hasData.value)
        assertFalse(model.state.value.busy)
        model.refresh()
        assertEquals(emptyList(), server.take())
        fixture.clock += 300
        model.refresh()
        assertEquals(listOf("51/revision"), server.take())
        assertNotNull(model.state.value.revisionConfirmation?.lastSuccess)
        server.publish("51", "B", "架空科目B")
        model.refresh(force = true)
        assertEquals(listOf("51/revision", "51"), server.take())
        assertEquals("架空科目B", fixture.name(model))

        server.status = 503
        val reopened = fixture.open()
        reopened.loadIfNeeded()
        reopened.waitForLoad()
        assertEquals("架空科目B", fixture.name(reopened))
        assertTrue(reopened.hasData.value)
        assertEquals(model.state.value.revisionConfirmation, reopened.state.value.revisionConfirmation)
        assertEquals(emptyList(), server.take())
    }

    @Test fun failuresAndMissingDataKeepTheSavedData() = test { fixture ->
        val server = fixture.server
        server.publish("51", "A", "架空科目A")
        val model = fixture.open()
        model.refresh()
        val bytes = assertNotNull(fixture.documents.read(SAVED))
        fun kept(reason: String) {
            assertContentEquals(bytes, fixture.documents.read(SAVED), reason)
            assertEquals("架空科目A", fixture.name(model), reason)
        }
        server.status = 503
        model.refresh(force = true)
        assertEquals(SyllabusError(SyllabusError.Code.unavailable).localizedDescription, model.state.value.message)
        assertTrue(model.state.value.failed)
        kept("503")
        server.status = 404
        model.refresh(force = true)
        assertFalse(model.state.value.failed)
        kept("404")
        server.status = 200
        server.publish("51", "B", "架空科目B", department = "50")
        model.refresh(force = true)
        assertEquals(SyllabusError(SyllabusError.Code.invalidData).localizedDescription, model.state.value.message)
        kept("another department")
        for (body in listOf("{", """{"schemaVersion":4}""")) {
            server.published["51"] = Published("B".repeat(43), "2032", body.encodeToByteArray())
            model.refresh(force = true)
            assertTrue(model.state.value.failed)
            kept(body)
        }
        server.publish("51", "B", "架空科目B")
        fixture.documents.beforeWrite = { if (it == SAVED) error("Full") }
        model.refresh(force = true)
        assertEquals(SyllabusError(SyllabusError.Code.storage).localizedDescription, model.state.value.message)
        kept("a full device")
        fixture.documents.beforeWrite = {}
        model.refresh(force = true)
        assertFalse(model.state.value.failed)
        assertEquals("架空科目B", fixture.name(model))
    }

    @Test fun nothingDistributedIsNotAFailureAndAppearsLater() = test { fixture ->
        val model = fixture.open()
        model.refresh()
        assertNull(model.state.value.message)
        assertFalse(model.state.value.failed)
        assertFalse(model.hasData.value)
        assertNull(fixture.name(model))
        fixture.server.publish("51", "A", "架空科目A")
        fixture.clock += 300
        model.refresh()
        assertEquals("架空科目A", fixture.name(model))
    }

    @Test fun dataOfAnotherSchoolYearIsNeverUsedOrDownloaded() = test { fixture ->
        val server = fixture.server
        // The setting keeps the department across the years.
        fixture.setting = "51"
        for (announced in listOf("2031", "2033", null, "32", "２０３２")) {
            server.publish("51", "L", "架空科目L", year = 2031, announced = announced)
            val model = fixture.open()
            model.refresh()
            assertNull(fixture.name(model), announced)
            assertFalse(model.hasData.value, announced)
            assertFalse(model.state.value.failed, announced)
            assertEquals(listOf("51/revision"), server.take(), announced)
        }
        // A wrong header is found in the data.
        server.publish("51", "L", "架空科目L", year = 2031, announced = "2032")
        val model = fixture.open()
        model.refresh()
        assertTrue(model.state.value.failed)
        assertNull(fixture.name(model))
        assertNull(fixture.documents.read(SAVED))

        server.publish("51", "A", "架空科目A")
        model.refresh(force = true)
        assertEquals("架空科目A", fixture.name(model))
        server.publish("51", "N", "架空科目N", year = 2033)
        server.take()
        model.refresh(force = true)
        assertEquals("架空科目A", fixture.name(model))
        assertEquals(listOf("51/revision"), server.take())

        fixture.today = LocalDate.of(2033, 4, 1)
        assertNull(fixture.name(model))
        model.refresh()
        assertEquals("架空科目N", fixture.name(model))
        fixture.today = LocalDate.of(2034, 4, 1)
        model.refresh()
        assertNull(model.state.value.current)
        assertFalse(model.hasData.value)
    }

    @Test fun theDepartmentIsFollowedAndAnEarlierAnswerIsDropped() = test { fixture ->
        val server = fixture.server
        server.publish("51", "A", "架空科目A")
        server.publish("50", "E", "架空科目E")
        for (path in listOf("51/revision", "51")) {
            val model = fixture.open()
            fixture.className = "3_IT"
            val gate = CompletableDeferred<Unit>()
            server.held = path to gate
            val late = async { model.refresh(force = true) }
            runUntilHeld(server)
            assertTrue(model.state.value.busy)
            fixture.className = "3_ES"
            assertNull(fixture.name(model))
            model.refresh()
            assertEquals("架空科目E", fixture.name(model))
            gate.complete(Unit)
            late.await()
            runCurrent()
            assertEquals("架空科目E", fixture.name(model))
            assertFalse(model.state.value.busy)
            assertFalse(model.state.value.failed)
            val reopened = fixture.open()
            reopened.loadIfNeeded()
            reopened.waitForLoad()
            assertEquals("架空科目E", fixture.name(reopened))
            fixture.documents.removeAll("syllabus/")
        }
    }

    @Test fun anUnavailableDepartmentDoesNotShowTheEarlierOne() = test { fixture ->
        fixture.server.publish("51", "A", "架空科目A")
        val model = fixture.open()
        model.refresh()
        fixture.setting = "50"
        fixture.server.status = 503
        model.refresh()
        assertNull(fixture.name(model))
        assertNull(model.state.value.current)
        assertNull(model.state.value.revisionConfirmation)
        assertTrue(model.state.value.failed)
        assertFalse(model.hasData.value)
        // The saved data is still there for the way back.
        fixture.setting = ""
        model.refresh()
        assertEquals("架空科目A", fixture.name(model))
        assertTrue(model.hasData.value)
    }

    @Test fun withoutADepartmentOnlyTheExistenceIsAsked() = test { fixture ->
        val server = fixture.server
        for (name in listOf("", "1_2")) {
            fixture.className = name
            server.published.clear()
            val model = fixture.open()
            model.refresh()
            assertFalse(model.hasData.value)
            server.publish("49", "L", "架空科目L", year = 2031)
            model.refresh(force = true)
            assertFalse(model.hasData.value)
            server.publish("49", "P", "架空科目P")
            model.refresh(force = true)
            assertTrue(model.hasData.value)
            assertNull(model.state.value.current)
            assertNull(fixture.documents.read(SAVED))
            assertTrue(server.take().all { it == "49/revision" })
            server.status = 503
            model.refresh(force = true)
            assertFalse(model.state.value.failed)
            assertNull(model.state.value.message)
            server.status = 200
        }
    }

    @Test fun damagedDataIsObtainedAgain() = test { fixture ->
        fixture.server.publish("51", "A", "架空科目A")
        fixture.documents.write(SAVED, byteArrayOf(0))
        fixture.server.status = 503
        val model = fixture.open()
        model.refresh()
        val lines = assertNotNull(model.state.value.message).lines()
        assertEquals(2, lines.size)
        assertEquals(SyllabusError(SyllabusError.Code.unavailable).localizedDescription, lines[1])
        assertNull(fixture.name(model))
        fixture.server.status = 200
        model.refresh(force = true)
        assertFalse(model.state.value.failed)
        assertEquals("架空科目A", fixture.name(model))
    }

    @Test fun aRunningDownloadLeavesNothingAfterTheDeletion() = test { fixture ->
        val server = fixture.server
        server.publish("51", "A", "架空科目A")
        val model = fixture.open()
        val gate = CompletableDeferred<Unit>()
        server.held = "51" to gate
        val late = async { model.refresh() }
        runUntilHeld(server)
        model.resetForRetention()
        fixture.documents.removeAll("")
        gate.complete(Unit)
        late.await()
        runCurrent()
        assertNull(fixture.documents.read(SAVED))
        assertEquals(emptyList(), fixture.documents.keys(""))
        assertFalse(model.state.value.ready)
        assertFalse(model.hasData.value)
        server.take()
        model.refresh(force = true)
        assertEquals(emptyList(), server.take())
        model.resumeAfterRetention()
        model.refresh()
        assertEquals("架空科目A", fixture.name(model))
    }

    @Test fun aDeletionDuringTheWriteKeepsNothing() = test { fixture ->
        fixture.server.publish("51", "A", "架空科目A")
        val model = fixture.open()
        fixture.documents.beforeWrite = { if (it == SAVED) model.resetForRetention() }
        model.refresh()
        assertEquals(emptyList(), fixture.documents.keys(""))
        assertNull(model.state.value.current)
        assertFalse(model.state.value.ready)
        assertNull(fixture.name(model))
    }
}
