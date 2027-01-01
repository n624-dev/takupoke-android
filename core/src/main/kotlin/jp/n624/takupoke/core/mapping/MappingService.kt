package jp.n624.takupoke.core.mapping

import jp.n624.takupoke.core.common.BoundedHTTPResponse
import jp.n624.takupoke.core.common.HttpNetwork
import jp.n624.takupoke.core.common.HttpRequest
import jp.n624.takupoke.core.common.HttpResponse

const val API_BASE_URL = "https://takupoke-api.n624.jp"

class MappingService(private val network: HttpNetwork, private val baseURL: String = API_BASE_URL) {
    /** Asks a public revision address without credentials. [inspect] receives the response of a confirmed revision. */
    suspend fun checkRevision(
        installed: String?, path: String, refusalMaximum: Int = 0, inspect: (HttpResponse) -> Unit = {},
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
                inspect(response)
                MappingRevisionResult.Unchanged
            }
            200 -> {
                val revision = tag?.takeIf { it.length == 45 && it.first() == '"' && it.last() == '"' }?.substring(1, 44)
                if (revision == null || !MappingRevisionResult.isValidRevision(revision)) throw MappingError.InvalidResponse()
                inspect(response)
                if (revision == installed) MappingRevisionResult.Unchanged else MappingRevisionResult.Available(revision)
            }
            else -> throw failure(response.statusCode, response.body)
        }
    }
}
