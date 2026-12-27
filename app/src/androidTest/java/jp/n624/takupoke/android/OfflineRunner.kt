package jp.n624.takupoke.android

import android.app.Application
import android.content.Context
import androidx.test.runner.AndroidJUnitRunner
import java.io.IOException
import jp.n624.takupoke.core.common.HttpNetwork
import jp.n624.takupoke.core.common.HttpRequest
import jp.n624.takupoke.core.common.HttpResponse

/** The application of the device tests cannot reach the network, not even from background work. */
class OfflineRunner : AndroidJUnitRunner() {
    override fun newApplication(cl: ClassLoader, className: String, context: Context): Application {
        // An emulator that lost its memory limit gives 16 MB. No phone does, and the tests would only stall.
        val limit = Runtime.getRuntime().maxMemory() / (1024 * 1024)
        check(limit >= 64) { "The test device gives apps only $limit MB" }
        return super.newApplication(cl, OfflineApplication::class.java.name, context)
    }
}

class OfflineApplication : TakupokeApplication() {
    override fun createNetwork() = OfflineNetwork

    /** The scheduled check may become due during a test. With no files of its own it would give back the permissions of the test's files. */
    override suspend fun refreshInBackground() = Unit
}

object OfflineNetwork : HttpNetwork {
    override suspend fun read(request: HttpRequest, maximum: Int): HttpResponse =
        throw IOException("Device tests have no network")
}
