package jp.n624.takupoke.core.mapping

import jp.n624.takupoke.core.common.HttpResponse
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class MappingServiceTest {
    private val paths = listOf("mapping-revision", "v2/links/public/revision", "v2/links/campus/revision", "timetable-times-revision", "v2/syllabus/revision")
    private val network = StubNetwork { request ->
        val matches = request.headers["If-None-Match"] == "\"$fictionalRevision\"" && "Authorization" !in request.headers
        val isRevision = request.path.removePrefix("/") in paths
        when (request.host) {
            "unchanged.example.test" -> notModified("\"$fictionalRevision\"").takeIf { matches && isRevision }
            "wrong-tag.example.test" -> notModified("\"${"B".repeat(43)}\"").takeIf { matches && isRevision }
            "weak-tag.example.test" -> notModified("W/\"$fictionalRevision\"").takeIf { matches && isRevision }
            "missing-tag.example.test" -> notModified(null).takeIf { matches && isRevision }
            "changed.example.test" -> HttpResponse(200, mapOf("ETag" to "\"$fictionalRevision\"")).takeIf { isRevision }
            "failure.example.test" -> HttpResponse(503)
            "mismatch.example.test" -> HttpResponse(
                200,
                mapOf(
                    "Content-Type" to "application/zip", "X-Mapping-Version" to "v1",
                    "X-Mapping-Revision" to "B".repeat(43), "ETag" to "\"zip\"",
                ),
                byteArrayOf(0x50, 0x4B, 0x03, 0x04),
            ).takeIf { request.headers["Authorization"] == "Bearer fake-access-token" }
            else -> null
        } ?: HttpResponse(400)
    }

    private fun notModified(tag: String?) = HttpResponse(304, listOfNotNull(tag).associateBy { "ETag" })
    private fun service(host: String) = MappingService(network, "https://$host")

    @Test fun revisionCheckUsesConditionalRequestAndNoCredentials() = runTest {
        assertEquals(MappingRevisionResult.Unchanged, service("unchanged.example.test").checkRevision(fictionalRevision))
        assertNull(network.requests.single().headers["Authorization"])
        assertEquals("/mapping-revision", network.requests.single().path)
    }

    @Test fun changedRevisionDoesNotDownloadZip() = runTest {
        val result = service("changed.example.test").checkRevision(installed = null)
        assertEquals(MappingRevisionResult.Available(fictionalRevision), result)
        assertEquals(1, network.requests.size)
    }

    @Test fun differentPrivateRevisionCannotBeAdopted() = runTest {
        assertFailsWith<MappingError.ChangedDuringDownload> {
            service("mismatch.example.test").download("fake-access-token", fictionalRevision)
        }
    }

    @Test fun allRevisionEndpointsDistinguishMissingSameAndChangedData() = runTest {
        for (path in paths) {
            val changed = service("changed.example.test")
            val available = MappingRevisionResult.Available(fictionalRevision)
            assertEquals(available, changed.checkRevision(null, path))
            assertEquals(MappingRevisionResult.Unchanged, changed.checkRevision(fictionalRevision, path))
            assertEquals(available, changed.checkRevision("B".repeat(43), path))
            assertEquals(MappingRevisionResult.Unchanged, service("unchanged.example.test").checkRevision(fictionalRevision, path))
        }
    }

    @Test fun revisionFailureIsNotReportedAsCurrentForAnyEndpoint() = runTest {
        for (path in paths) {
            assertFailsWith<MappingError.Unavailable> { service("failure.example.test").checkRevision(fictionalRevision, path) }
        }
    }

    @Test fun notModifiedRequiresMatchingValidatorForAllPrivateResources() = runTest {
        for (path in paths) {
            for (host in listOf("wrong-tag.example.test", "missing-tag.example.test")) {
                assertFailsWith<MappingError.InvalidResponse>("$path $host") { service(host).checkRevision(fictionalRevision, path) }
            }
            for (host in listOf("unchanged.example.test", "weak-tag.example.test")) {
                assertEquals(MappingRevisionResult.Unchanged, service(host).checkRevision(fictionalRevision, path))
            }
        }
    }
}
