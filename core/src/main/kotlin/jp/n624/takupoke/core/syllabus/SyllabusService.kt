package jp.n624.takupoke.core.syllabus

import jp.n624.takupoke.core.common.BoundedHTTPResponse
import jp.n624.takupoke.core.common.HttpNetwork
import jp.n624.takupoke.core.common.HttpRequest
import jp.n624.takupoke.core.mapping.API_BASE_URL
import jp.n624.takupoke.core.mapping.MappingRevisionResult
import jp.n624.takupoke.core.mapping.MappingService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant

class SyllabusService(private val network: HttpNetwork, private val baseURL: String = API_BASE_URL) {
    suspend fun revision(installed: String?): MappingRevisionResult =
        MappingService(network, baseURL).checkRevision(installed, "v2/syllabus/revision")

    suspend fun download(revision: String?): SavedSyllabus {
        if (revision != null && !MappingRevisionResult.isValidRevision(revision)) throw SyllabusError(SyllabusError.Code.invalidData)
        val request = HttpRequest("$baseURL/v2/syllabus", mapOf("Accept" to "application/json"))
        val response = BoundedHTTPResponse.read(request, network, SyllabusData.maximumBytes)
        val isJSON = response.header("Content-Type")?.lowercase()?.startsWith("application/json") == true
        if (response.statusCode != 200 || !isJSON) throw SyllabusError(SyllabusError.Code.unavailable)
        val received = response.header("X-Syllabus-Revision")
        if (received == null || !MappingRevisionResult.isValidRevision(received)) throw SyllabusError(SyllabusError.Code.invalidData)
        if (revision != null && received != revision) throw SyllabusError(SyllabusError.Code.changed)
        val data = withContext(Dispatchers.Default) { SyllabusData.decode(response.body) }
        return SavedSyllabus(received, Instant.now(), data)
    }
}
