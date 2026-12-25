package jp.n624.takupoke.core.mapping

import jp.n624.takupoke.core.common.BoundedHTTPResponse
import jp.n624.takupoke.core.common.HttpNetwork
import jp.n624.takupoke.core.common.HttpRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

const val API_BASE_URL = "https://takupoke-api.n624.jp"

class MappingService(private val network: HttpNetwork, private val baseURL: String = API_BASE_URL) {
    /** Asks a public revision address without credentials. */
    suspend fun checkRevision(installed: String?, path: String = "mapping-revision"): MappingRevisionResult {
        val requestedTag = installed?.takeIf(MappingPackage::validRevision)?.let { "\"$it\"" }
        val headers = buildMap {
            put("Cache-Control", "no-cache")
            if (requestedTag != null) put("If-None-Match", requestedTag)
        }
        val response = BoundedHTTPResponse.read(HttpRequest("$baseURL/$path", headers), network, maximum = 0)
        val tag = response.header("ETag")
        return when (response.statusCode) {
            304 -> {
                if (requestedTag == null || (tag != requestedTag && tag != "W/$requestedTag")) throw MappingError.InvalidResponse()
                MappingRevisionResult.Unchanged
            }
            200 -> {
                val revision = tag?.takeIf { it.length == 45 && it.first() == '"' && it.last() == '"' }?.substring(1, 44)
                if (revision == null || !MappingPackage.validRevision(revision)) throw MappingError.InvalidResponse()
                if (revision == installed) MappingRevisionResult.Unchanged else MappingRevisionResult.Available(revision)
            }
            else -> throw MappingError.Unavailable()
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
