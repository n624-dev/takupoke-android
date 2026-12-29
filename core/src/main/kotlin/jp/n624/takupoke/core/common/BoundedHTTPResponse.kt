package jp.n624.takupoke.core.common

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import jp.n624.takupoke.core.l10n.tr
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withTimeoutOrNull

class HttpRequest(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val method: String = "GET",
    val body: ByteArray? = null,
    val refusalMaximum: Int = 0,
)

class HttpResponse(val statusCode: Int, headers: Map<String, String> = emptyMap(), val body: ByteArray = ByteArray(0)) {
    val headers: Map<String, String> = headers.mapKeys { it.key.lowercase() }
    fun header(name: String): String? = headers[name.lowercase()]
}

/**
 * The network, replaceable in tests. No redirects, cookies or cache. The body is read for status 200 only
 * (a 304 with a body is an error); an opted-in request can also read a bounded 403 refusal.
 */
interface HttpNetwork {
    suspend fun read(request: HttpRequest, maximum: Int): HttpResponse
    fun close() {}
}

object BoundedHTTPResponse {
    sealed class Failure(private val key: String) : IOException(key) {
        /** Text for the screen. */
        val errorDescription: String get() = tr(key)

        class UnexpectedResponse : Failure("配信元からの応答を確認できませんでした。")
        class SizeExceeded : Failure("受信データのサイズが上限を超えました。")
        class DeadlineExceeded : Failure("通信が制限時間を超えました。")
    }

    /** Time (seconds) shared by every request of one operation: `withContext(CommunicationBudget()) { ... }`. */
    class CommunicationBudget(
        total: Double = 180.0,
        private val perRequest: Double = 60.0,
        private val now: () -> Double = { System.nanoTime() / 1e9 },
    ) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<CommunicationBudget>

        private class Outcome<T>(val value: T)

        private var remaining = total

        suspend fun <T> read(operation: suspend () -> T): T {
            val start = now()
            // Reserve the available allowance while this request owns it.
            val allowed = synchronized(this) { min(perRequest, remaining).also { remaining -= it } }
            if (allowed <= 0) throw Failure.DeadlineExceeded()
            try {
                val outcome = withTimeoutOrNull(max(1L, (allowed * 1000).toLong())) { Outcome(operation()) }
                if (outcome == null || now() - start >= allowed) throw Failure.DeadlineExceeded()
                return outcome.value
            } finally {
                val spent = min(allowed, max(0.0, now() - start))
                synchronized(this) { remaining += allowed - spent }
            }
        }
    }

    /** Sends within the budget of the caller's context, or within 60 seconds. */
    suspend fun read(request: HttpRequest, network: HttpNetwork, maximum: Int): HttpResponse {
        val budget = currentCoroutineContext()[CommunicationBudget] ?: CommunicationBudget(total = 60.0)
        return budget.read { network.read(request, maximum) }
    }

    /** Reads at most [maximum] bytes; [check] throws when the caller was cancelled. */
    fun collect(stream: InputStream, expectedLength: Long, maximum: Int, check: () -> Unit = {}): ByteArray {
        if (maximum < 0 || expectedLength > maximum) throw Failure.SizeExceeded()
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(32 * 1024)
        while (true) {
            check()
            // One byte beyond the limit is enough to know that it is exceeded.
            val wanted = minOf(buffer.size.toLong(), maximum.toLong() - output.size() + 1).toInt()
            val count = stream.read(buffer, 0, wanted)
            if (count < 0) return output.toByteArray()
            if (output.size() + count > maximum) throw Failure.SizeExceeded()
            output.write(buffer, 0, count)
        }
    }
}
