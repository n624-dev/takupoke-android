package jp.n624.takupoke.core.syllabus

import jp.n624.takupoke.core.common.BoundedHTTPResponse
import jp.n624.takupoke.core.common.HttpNetwork
import jp.n624.takupoke.core.common.HttpRequest
import jp.n624.takupoke.core.common.HttpResponse
import jp.n624.takupoke.core.mapping.API_BASE_URL
import jp.n624.takupoke.core.mapping.MappingRevisionResult
import jp.n624.takupoke.core.mapping.MappingService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant

/** The syllabus of one department. It is public, so it is obtained without a sign-in. */
class SyllabusDepartmentService(private val network: HttpNetwork, private val baseURL: String = API_BASE_URL) {
    /** Nothing is distributed for the department yet. This is not a failure. */
    class NotDistributed : Exception()

    /** [openingYear] is null when the answer does not name one in the agreed form. */
    class Revision(val result: MappingRevisionResult, val openingYear: Int?)

    suspend fun revision(departmentID: String, installed: String?): Revision {
        var year: Int? = null
        val result = MappingService(network, baseURL).checkRevision(
            installed, "v3/syllabus/$departmentID/revision", inspect = { year = announcedYear(it) },
        ) { status, _ -> if (status == 404) NotDistributed() else SyllabusError(SyllabusError.Code.unavailable) }
        return Revision(result, year)
    }

    /** Only this [revision] of this [openingYear] is accepted. */
    suspend fun download(departmentID: String, openingYear: Int, revision: String): SavedSyllabusDepartment {
        val request = HttpRequest("$baseURL/v3/syllabus/$departmentID", mapOf("Accept" to "application/json"))
        val response = BoundedHTTPResponse.read(request, network, SyllabusDepartmentData.maximumBytes)
        if (response.statusCode == 404) throw NotDistributed()
        val isJSON = response.header("Content-Type")?.lowercase()?.startsWith("application/json") == true
        if (response.statusCode != 200 || !isJSON) throw SyllabusError(SyllabusError.Code.unavailable)
        val received = response.header("X-Syllabus-Revision")
        if (received == null || !MappingRevisionResult.isValidRevision(received)) throw SyllabusError(SyllabusError.Code.invalidData)
        if (received != revision) throw SyllabusError(SyllabusError.Code.changed)
        val data = withContext(Dispatchers.Default) { SyllabusDepartmentData.decode(response.body) }
        if (data.departmentId != departmentID || data.openingYear != openingYear || announcedYear(response) != openingYear) {
            throw SyllabusError(SyllabusError.Code.invalidData)
        }
        return SavedSyllabusDepartment(received, Instant.now(), data)
    }

    private fun announcedYear(response: HttpResponse): Int? =
        response.header("X-Syllabus-Year")?.takeIf { text -> text.length == 4 && text.all { it in '0'..'9' } }?.toInt()
}
