package jp.n624.takupoke.android.shell

import java.io.IOException
import java.util.concurrent.TimeUnit
import jp.n624.takupoke.core.common.BoundedHTTPResponse
import jp.n624.takupoke.core.common.HttpNetwork
import jp.n624.takupoke.core.common.HttpRequest
import jp.n624.takupoke.core.common.HttpResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** HTTPS without redirects, cookies or cache. Cancelling the coroutine cancels the transfer. */
class OkHttpNetwork : HttpNetwork {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .cookieJar(CookieJar.NO_COOKIES)
        .build()

    @OptIn(InternalCoroutinesApi::class)
    override suspend fun read(request: HttpRequest, maximum: Int): HttpResponse = withContext(Dispatchers.IO) {
        if (!request.url.startsWith("https://")) throw BoundedHTTPResponse.Failure.UnexpectedResponse()
        val job = currentCoroutineContext().job
        val builder = Request.Builder().url(request.url)
        request.headers.forEach { (name, value) -> builder.header(name, value) }
        builder.method(request.method, request.body?.toRequestBody())
        val call = client.newCall(builder.build())
        val handle = job.invokeOnCompletion(onCancelling = true) { call.cancel() }
        try {
            call.execute().use { response ->
                val headers = response.headers.toMultimap().mapValues { it.value.joinToString(", ") }
                val source = response.body
                val body = when {
                    source == null -> ByteArray(0)
                    response.code == 200 -> BoundedHTTPResponse.collect(
                        source.byteStream(), if (request.method == "HEAD") -1 else source.contentLength(), maximum,
                    ) { job.ensureActive() }
                    // A 304 can advertise the length a 200 would have used.
                    response.code == 304 -> BoundedHTTPResponse.collect(source.byteStream(), -1, 0) { job.ensureActive() }
                    response.code == 403 && request.refusalMaximum > 0 -> BoundedHTTPResponse.collect(
                        source.byteStream(), source.contentLength(), request.refusalMaximum,
                    ) { job.ensureActive() }
                    else -> ByteArray(0)
                }
                HttpResponse(response.code, headers, body)
            }
        } catch (error: IOException) {
            job.ensureActive()
            throw error
        } finally {
            handle.dispose()
        }
    }

    override fun close() {
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
    }
}
