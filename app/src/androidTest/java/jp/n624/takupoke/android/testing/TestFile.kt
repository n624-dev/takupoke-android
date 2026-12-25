package jp.n624.takupoke.android.testing

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import androidx.test.platform.app.InstrumentationRegistry

/** A file that the app can open through the Storage Access Framework, as if the user had chosen it. */
class TestFile(val name: String, bytes: ByteArray? = null) {
    val uri: Uri = DocumentsContract.buildDocumentUri("jp.n624.takupoke.android.test.files", name)
    private val resolver get() = InstrumentationRegistry.getInstrumentation().targetContext.contentResolver

    private var modified = 0L

    init {
        if (bytes == null) remove() else write(bytes)
    }

    /** Replaces the content and tells the observers. The modification time always moves forward. */
    fun write(bytes: ByteArray) {
        modified = maxOf(modified + 2_000, System.currentTimeMillis())
        call("write", Bundle().apply { putByteArray("bytes", bytes); putLong("modified", modified) })
    }

    /** The file no longer exists. */
    fun remove() = call("remove")

    /** What the system file chooser returns for this file. */
    val selection: Intent
        get() = Intent().setData(uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)

    private fun call(method: String, extras: Bundle? = null) {
        resolver.call(Uri.parse("content://jp.n624.takupoke.android.test.files.control"), method, name, extras)
    }
}

/**
 * Runs [block] while the system file chooser answers with [file] at once, or with a cancellation for null.
 * Returns how often the chooser was opened.
 */
fun answeringFileChooser(file: TestFile?, block: () -> Unit): Int {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val code = if (file == null) Activity.RESULT_CANCELED else Activity.RESULT_OK
    val filters = listOf(Intent.ACTION_OPEN_DOCUMENT, Intent.ACTION_GET_CONTENT).map { action ->
        IntentFilter(action).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            addDataType("*/*")
        }
    }
    val monitors = filters.map { instrumentation.addMonitor(it, Instrumentation.ActivityResult(code, file?.selection), true) }
    try {
        block()
        return monitors.sumOf { it.hits }
    } finally {
        monitors.forEach(instrumentation::removeMonitor)
    }
}
