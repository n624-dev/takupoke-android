package jp.n624.takupoke.core.mapping

import jp.n624.takupoke.core.common.BoundedHTTPResponse
import jp.n624.takupoke.core.common.HttpNetwork
import jp.n624.takupoke.core.common.HttpRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

const val API_BASE_URL = "https://takupoke-api.n624.jp"

class MappingService(private val network: HttpNetwork, private val baseURL: String = API_BASE_URL) {
    /** Asks a public revision address without credentials. */
    suspend fun checkRevision(
        installed: String?, path: String = "mapping-revision", refusalMaximum: Int = 0,
        failure: (Int, ByteArray) -> Exception = { _, _ -> MappingError.Unavailable() },
    ): MappingRevisionResult {
        val requestedTag = installed?.takeIf(MappingRevisionResult::isValidRevision)?.let { "\"$it\"" }
        val headers = buildMap {
            put("Cache-Control", "no-cache")
            if (requestedTag != null) put("If-None-Match", requestedTag)
        }
        val response = BoundedHTTPResponse.read(HttpRequest("$baseURL/$path", headers, refusalMaximum = refusalMaximum), network, maximum = 0)
        if (response.statusCode in listOf(200, 304) && response.body.isNotEmpty()) throw MappingError.InvalidResponse()
        val tag = response.header("ETag")
        return when (response.statusCode) {
            304 -> {
                if (requestedTag == null || (tag != requestedTag && tag != "W/$requestedTag")) throw MappingError.InvalidResponse()
                MappingRevisionResult.Unchanged
            }
            200 -> {
                val revision = tag?.takeIf { it.length == 45 && it.first() == '"' && it.last() == '"' }?.substring(1, 44)
                if (revision == null || !MappingRevisionResult.isValidRevision(revision)) throw MappingError.InvalidResponse()
                if (revision == installed) MappingRevisionResult.Unchanged else MappingRevisionResult.Available(revision)
            }
            else -> throw failure(response.statusCode, response.body)
        }
    }

    suspend fun download(accessToken: String, expectedRevision: String): SavedMapping {
        if (!MappingPackage.validRevision(expectedRevision) || accessToken.isEmpty()) throw MappingError.InvalidResponse()
        val request = HttpRequest(
            "$baseURL/mappings/current",
            mapOf("Authorization" to "Bearer $accessToken", "Accept" to "application/zip"),
        )
        val response = BoundedHTTPResponse.read(request, network, MappingPackage.MAXIMUM_ARCHIVE_BYTES)
        if (response.statusCode == 401 || response.statusCode == 403) throw MappingError.Authentication()
        val isArchive = response.header("Content-Type")?.lowercase()?.startsWith("application/zip") == true
        if (response.statusCode != 200 || !isArchive) throw MappingError.Unavailable()
        val version = response.header("X-Mapping-Version") ?: throw MappingError.Unavailable()
        val revision = response.header("X-Mapping-Revision") ?: throw MappingError.Unavailable()
        val archiveETag = response.header("ETag") ?: throw MappingError.Unavailable()
        if (revision != expectedRevision) throw MappingError.ChangedDuringDownload()
        // Several megabytes of JSON: not on the caller's thread.
        return withContext(Dispatchers.Default) { MappingPackage.decode(response.body, version, revision, archiveETag) }
    }
}
