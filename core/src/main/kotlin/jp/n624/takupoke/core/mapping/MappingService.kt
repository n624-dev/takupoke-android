package jp.n624.takupoke.core.mapping

import jp.n624.takupoke.core.common.BoundedHTTPResponse
import jp.n624.takupoke.core.common.HttpNetwork
import jp.n624.takupoke.core.common.HttpRequest

const val API_BASE_URL = "https://takupoke-api.n624.jp"

class MappingService(private val network: HttpNetwork, private val baseURL: String = API_BASE_URL) {
    /** Asks a public revision address without credentials. */
    suspend fun checkRevision(installed: String?, path: String): MappingRevisionResult {
        val requestedTag = installed?.takeIf(MappingRevisionResult::isValidRevision)?.let { "\"$it\"" }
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
                if (revision == null || !MappingRevisionResult.isValidRevision(revision)) throw MappingError.InvalidResponse()
                if (revision == installed) MappingRevisionResult.Unchanged else MappingRevisionResult.Available(revision)
            }
            else -> throw MappingError.Unavailable()
        }
    }
}
