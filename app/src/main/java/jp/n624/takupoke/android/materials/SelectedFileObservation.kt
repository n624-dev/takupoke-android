package jp.n624.takupoke.android.materials

import android.content.ContentResolver
import android.database.ContentObserver
import android.net.Uri
import android.os.CancellationSignal
import android.provider.DocumentsContract
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import jp.n624.takupoke.core.materials.FileContentChangeGate
import jp.n624.takupoke.core.materials.FileContentVersion
import jp.n624.takupoke.core.materials.MaterialError
import jp.n624.takupoke.core.materials.ObservationEvents
import jp.n624.takupoke.core.materials.ReadReceipt
import jp.n624.takupoke.core.materials.SelectedFileObserving
import jp.n624.takupoke.core.materials.SelectedFileSource

/** What a provider says about one document. Its size and date may be missing. */
internal data class DocumentDescription(val name: String?, val modifiedAt: Long?, val size: Long?) {
    val version: FileContentVersion?
        get() = if (modifiedAt == null || size == null) null else FileContentVersion(modifiedAt, size)
}

internal fun ContentResolver.describe(uri: Uri, signal: CancellationSignal? = null): DocumentDescription {
    val columns = arrayOf(
        DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        DocumentsContract.Document.COLUMN_SIZE,
    )
    val cursor = query(uri, columns, null, null, null, signal) ?: throw MaterialError(MaterialError.Code.providerReadFailed)
    return cursor.use { row ->
        if (!row.moveToFirst()) throw MaterialError(MaterialError.Code.bookmarkUnresolved)
        fun number(name: String): Long? =
            row.getColumnIndex(name).takeIf { it >= 0 && !row.isNull(it) }?.let(row::getLong)?.takeIf { it > 0 }
        val name = row.getColumnIndex(columns[0]).takeIf { it >= 0 }?.let(row::getString)
        DocumentDescription(name, number(columns[1]), number(columns[2]))
    }
}

/** Which version of each document was read last. Shared by reading and observing. */
internal class DocumentReads {
    private class State(val gate: FileContentChangeGate = FileContentChangeGate(), var readAt: Long? = null)

    private val states = ConcurrentHashMap<String, State>()
    private fun state(url: String) = states.computeIfAbsent(url) { State() }

    fun receipt(url: String, version: FileContentVersion?) = ReadReceipt {
        val state = state(url)
        synchronized(state) {
            state.gate.record(version)
            state.readAt = System.nanoTime()
        }
    }

    fun ended(url: String) {
        val state = state(url)
        synchronized(state) { state.gate.readFailed() }
    }

    /**
     * Milliseconds until a read, or null when none is needed. Some providers announce a change whenever a document is
     * read; without a version that would never end, so such a document is read at most once a minute.
     */
    fun delayBeforeRead(url: String, version: FileContentVersion?): Long? {
        val state = state(url)
        synchronized(state) {
            if (!state.gate.shouldRefresh(version)) return null
            val readAt = state.readAt
            if (version != null || readAt == null) return 0
            return (UNVERSIONED_INTERVAL - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - readAt)).coerceAtLeast(0)
        }
    }

    private companion object {
        const val UNVERSIONED_INTERVAL = 60_000L
    }
}

/** Follows one document through its provider's change notifications. Provider calls can block, so none runs on the main thread. */
internal class SelectedFileObservation(
    private val resolver: ContentResolver,
    private val reads: DocumentReads,
    source: SelectedFileSource,
    private val events: ObservationEvents,
) : SelectedFileObserving {
    private val url = source.bookmark
    private val lock = Any()
    private var stopped = false
    private var waiting = false
    private var observer: ContentObserver? = null

    override fun start(requestInitialRefresh: Boolean) = threads.execute {
        val registered = register()
        if (synchronized(lock) { stopped }) unregister() else events.registered(registered)
        events.registrationEnded()
        if (requestInitialRefresh) check()
    }

    private fun register(): Boolean {
        val address = url ?: return false
        val created = object : ContentObserver(null) {
            override fun onChange(selfChange: Boolean) = threads.execute(::check)
        }
        return runCatching {
            resolver.registerContentObserver(Uri.parse(address), false, created)
            synchronized(lock) { observer = created }
        }.isSuccess
    }

    private fun check() {
        val address = url ?: return
        if (synchronized(lock) { stopped }) return
        // A failed query says nothing about the contents. The read that follows reports the problem.
        val version = runCatching { resolver.describe(Uri.parse(address)).version }.getOrNull()
        val delay = reads.delayBeforeRead(address, version) ?: return
        if (delay == 0L) {
            if (!synchronized(lock) { stopped }) events.changed()
            return
        }
        val schedule = synchronized(lock) { !waiting.also { waiting = true } }
        if (schedule) timer.schedule({
            synchronized(lock) { waiting = false }
            threads.execute(::check)
        }, delay, TimeUnit.MILLISECONDS)
    }

    override fun stop() {
        synchronized(lock) { stopped = true }
        threads.execute(::unregister)
    }

    private fun unregister() {
        val registered = synchronized(lock) { observer.also { observer = null } } ?: return
        runCatching { resolver.unregisterContentObserver(registered) }
    }

    override fun refreshCompleted() {
        url?.let(reads::ended)
    }

    private companion object {
        val threads = Executors.newCachedThreadPool { task -> Thread(task, "takupoke-file-observation").apply { isDaemon = true } }
        val timer = Executors.newSingleThreadScheduledExecutor { task -> Thread(task, "takupoke-file-timer").apply { isDaemon = true } }
    }
}
