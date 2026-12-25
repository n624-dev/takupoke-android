package jp.n624.takupoke.android

import android.app.Application
import android.content.Context
import androidx.test.runner.AndroidJUnitRunner
import java.io.IOException
import jp.n624.takupoke.android.shell.ApplicationData
import jp.n624.takupoke.core.common.HttpNetwork
import jp.n624.takupoke.core.common.HttpRequest
import jp.n624.takupoke.core.common.HttpResponse

/** The application of the device tests cannot reach the network, not even from background work. */
class OfflineRunner : AndroidJUnitRunner() {
    override fun newApplication(cl: ClassLoader, className: String, context: Context): Application =
        super.newApplication(cl, OfflineApplication::class.java.name, context)
}

class OfflineApplication : TakupokeApplication() {
    override fun createData() = ApplicationData(this, OfflineNetwork)
}

object OfflineNetwork : HttpNetwork {
    override suspend fun read(request: HttpRequest, maximum: Int): HttpResponse =
        throw IOException("Device tests have no network")
}
