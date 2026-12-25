package jp.n624.takupoke.core.times

import jp.n624.takupoke.core.common.BoundedHTTPResponse
import jp.n624.takupoke.core.common.HttpNetwork
import jp.n624.takupoke.core.common.HttpRequest
import jp.n624.takupoke.core.mapping.API_BASE_URL
import jp.n624.takupoke.core.mapping.MappingPackage
import jp.n624.takupoke.core.mapping.MappingRevisionResult
import jp.n624.takupoke.core.mapping.MappingService
import jp.n624.takupoke.core.mapping.wireJson
import java.time.Instant

class TimetableTimesService(private val network: HttpNetwork, private val baseURL: String = API_BASE_URL) {
    suspend fun revision(installed: String?): MappingRevisionResult =
        MappingService(network, baseURL).checkRevision(installed, "timetable-times-revision")

    suspend fun download(token: String, revision: String): SavedTimetableTimes {
        if (!MappingPackage.validRevision(revision) || token.isEmpty()) throw TimetableTimesError.InvalidData()
        val request = HttpRequest("$baseURL/timetable-times", mapOf("Authorization" to "Bearer $token"))
        val response = BoundedHTTPResponse.read(request, network, maximum = 128 * 1024)
        if (response.statusCode == 401 || response.statusCode == 403) throw TimetableTimesError.Authentication()
        val isJson = response.header("Content-Type")?.lowercase()?.startsWith("application/json") == true
        if (response.statusCode != 200 || !isJson) throw TimetableTimesError.Unavailable()
        if (response.header("X-Timetable-Times-Revision") != revision) throw TimetableTimesError.Changed()
        val data = try {
            wireJson.decodeFromString(TimetableTimes.serializer(), response.body.decodeToString()).validated()
        } catch (_: IllegalArgumentException) {
            throw TimetableTimesError.InvalidData()
        }
        return SavedTimetableTimes(revision, Instant.now(), data)
    }
}
