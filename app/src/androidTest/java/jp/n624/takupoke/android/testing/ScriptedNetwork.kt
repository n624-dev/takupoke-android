package jp.n624.takupoke.android.testing

import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import jp.n624.takupoke.core.common.HttpNetwork
import jp.n624.takupoke.core.common.HttpRequest
import jp.n624.takupoke.core.common.HttpResponse

/**
 * Answers only the addresses given with [answer]; every other request fails like a missing connection
 * and is listed in [refused]. No test reaches a real server.
 */
class ScriptedNetwork : HttpNetwork {
    private val answers = ConcurrentHashMap<String, (HttpRequest) -> HttpResponse>()
    val requests = CopyOnWriteArrayList<HttpRequest>()
    val refused = CopyOnWriteArrayList<String>()

    /** Every request fails while this is set. */
    @Volatile var offline = false

    fun answer(url: String, reply: (HttpRequest) -> HttpResponse) {
        answers[url] = reply
    }

    /** Answers 304 for the current entity tag, as the services do. */
    fun answer(url: String, body: ByteArray, etag: String, headers: Map<String, String> = emptyMap()) = answer(url) { request ->
        val all = headers + ("ETag" to etag)
        if (request.headers["If-None-Match"]?.removePrefix("W/") == etag.removePrefix("W/")) HttpResponse(304, all)
        else HttpResponse(200, all, body)
    }

    fun forget(url: String) {
        answers.remove(url)
    }

    override suspend fun read(request: HttpRequest, maximum: Int): HttpResponse {
        requests += request
        val reply = answers[request.url].takeUnless { offline }
        if (reply == null) {
            refused += request.url
            throw IOException("No connection in this test")
        }
        return reply(request)
    }
}
