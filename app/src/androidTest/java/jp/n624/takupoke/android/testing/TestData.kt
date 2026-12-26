package jp.n624.takupoke.android.testing

import android.content.Context
import android.content.ContextWrapper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import jp.n624.takupoke.android.shell.AppPreferences
import jp.n624.takupoke.android.shell.ApplicationData
import jp.n624.takupoke.android.shell.LocalApplicationData
import jp.n624.takupoke.android.shell.TakupokeTheme
import jp.n624.takupoke.core.common.HttpNetwork
import jp.n624.takupoke.core.materials.OwnerQueue
import jp.n624.takupoke.core.materials.SelectedFilesModel
import kotlinx.coroutines.runBlocking

/** An [ApplicationData] with its own empty directory. Nothing is shared with the app or other tests. */
class TestData(
    val network: HttpNetwork = ScriptedNetwork(),
    private val root: File = newRoot(),
) : AutoCloseable {
    val context: Context = IsolatedContext(root)
    private val preferences = runBlocking { AppPreferences.Loader { context.noBackupFilesDir }.load() }
    val data: ApplicationData = onMain { ApplicationData(context, network, preferences) }

    /**
     * The state after the process ended and the app was started again. The files are copied, because
     * one process may not open a preference file twice.
     */
    fun relaunched(network: HttpNetwork = this.network): TestData {
        runBlocking { data.preferences.flush() }
        close(delete = false)
        val copy = newRoot()
        root.copyRecursively(copy, overwrite = true)
        root.deleteRecursively()
        return TestData(network, copy)
    }

    override fun close() = close(delete = true)

    private fun close(delete: Boolean) {
        onMain { data.close() }
        if (delete) root.deleteRecursively()
    }

    internal class IsolatedContext(private val root: File) :
        ContextWrapper(InstrumentationRegistry.getInstrumentation().targetContext) {
        override fun getApplicationContext(): Context = this
        override fun getNoBackupFilesDir(): File = File(root, "no_backup").apply { mkdirs() }
        override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
        override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
    }

    companion object {
        fun newRoot(): File {
            val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
            return File(cache, "test-data/${UUID.randomUUID()}").apply { mkdirs() }
        }
    }
}

/** Orders a test barrier with the model's reads without exposing its worker to the app. */
internal val SelectedFilesModel<*, *, *>.ownerQueue: OwnerQueue
    get() = SelectedFilesModel::class.java.getDeclaredField("queue").apply { isAccessible = true }.get(this) as OwnerQueue

/** One screen with the theme and the data it needs, for `setContent`. */
@Composable
fun AppContent(data: ApplicationData, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalApplicationData provides data) { TakupokeTheme(content = content) }
}

fun <T> onMain(block: () -> T): T {
    var result: Result<T>? = null
    InstrumentationRegistry.getInstrumentation().runOnMainSync { result = runCatching(block) }
    return result!!.getOrThrow()
}

/** Waits for work of the models; [message] names what did not happen. */
fun waitUntil(message: String, seconds: Int = 20, condition: () -> Boolean) {
    val end = System.nanoTime() + seconds * 1_000_000_000L
    while (!onMain(condition)) {
        if (System.nanoTime() > end) throw AssertionError("Timed out: $message")
        Thread.sleep(50)
    }
}
