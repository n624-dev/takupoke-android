package jp.n624.takupoke.core.syllabus

import jp.n624.takupoke.core.common.HttpNetwork
import jp.n624.takupoke.core.common.HttpRequest
import jp.n624.takupoke.core.common.HttpResponse
import jp.n624.takupoke.core.common.MemoryDocumentStore
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SyllabusModelTest {
    @Test fun replacementRepairAndRetentionKeepTheDataAndConfirmationTogether() = runTest {
        val documents = MemoryDocumentStore()
        val dispatcher = StandardTestDispatcher(testScheduler)
        var revision = "A".repeat(43)
        var status = 200
        var teachers = """["架空　甲","架空乙"]"""
        val requests = mutableListOf<HttpRequest>()
        val network = object : HttpNetwork {
            override suspend fun read(request: HttpRequest, maximum: Int): HttpResponse {
                requests += request
                assertNull(request.headers["Authorization"])
                assertEquals("GET", request.method)
                if (request.url.endsWith("/revision")) {
                    assertEquals(0, maximum)
                    return HttpResponse(200, mapOf("ETag" to "\"$revision\""))
                }
                assertTrue(request.url.endsWith("/v2/syllabus"))
                val body = """{"schemaVersion":2,"schoolId":1,"departments":[{"departmentId":"1","openingYear":2032,
                    "subjects":[{"subjectCode":"A","linkParameter":"subject_code","name":"架空科目","category":"専門",
                    "requirement":"必修","grades":[3],"quarters":["1Q"],"linkYear":2032,"teachers":$teachers}]}]}"""
                return HttpResponse(status, mapOf("Content-Type" to "application/json", "X-Syllabus-Revision" to revision),
                    body.encodeToByteArray())
            }
        }
        fun open() = SyllabusModel(documents, backgroundScope, network, dispatcher)
        val model = open()
        model.refresh()
        val original = assertNotNull(model.current)
        assertEquals(listOf("架空　甲", "架空乙"), original.data.departments.single().subjects.single().teachers)
        val bytes = assertNotNull(documents.read("syllabus/saved"))
        revision = "B".repeat(43)
        teachers = """["架空乙","架空乙"]"""
        model.refresh(force = true)
        assertEquals(SyllabusError(SyllabusError.Code.invalidData).localizedDescription, model.state.value.message)
        assertEquals(original, model.current)
        assertContentEquals(bytes, documents.read("syllabus/saved"))
        teachers = """["架空丙"]"""
        model.refresh(force = true)
        assertEquals(revision, model.current?.revision)
        assertFalse(model.state.value.failed)
        val reopened = open()
        reopened.loadIfNeeded()
        reopened.waitForLoad()
        assertEquals(model.current, reopened.current)
        assertEquals(assertNotNull(model.state.value.revisionConfirmation), reopened.state.value.revisionConfirmation)

        val damaged = byteArrayOf(0)
        documents.write("syllabus/saved", damaged)
        val repair = open()
        status = 503
        repair.refresh()
        val warning = assertNotNull(repair.storedReadWarning)
        assertEquals("$warning\n${SyllabusError(SyllabusError.Code.unavailable).localizedDescription}", repair.state.value.message)
        assertContentEquals(damaged, documents.read("syllabus/saved"))
        status = 200
        repair.refresh(force = true)
        assertNull(repair.storedReadWarning)
        assertEquals(model.current?.data, repair.current?.data)

        repair.resetForRetention()
        requests.clear()
        repair.refresh(force = true)
        assertTrue(requests.isEmpty())
        assertNull(repair.current)
        assertFalse(repair.state.value.ready)
        repair.resumeAfterRetention()
        repair.refresh()
        assertNotNull(repair.current)
    }
}
