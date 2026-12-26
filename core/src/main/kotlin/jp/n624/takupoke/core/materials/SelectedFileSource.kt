package jp.n624.takupoke.core.materials

import jp.n624.takupoke.core.common.Preference
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Source
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Step
import kotlinx.coroutines.Deferred

/** The original document of one selected file, never the app's saved copy. */
data class SelectedFileSource(val id: Source, val bookmark: String?) {
    constructor(id: Source, grant: SourceGrant?) : this(id, grant?.bookmark)
}

/** Main-thread scheduling: notifications during a read wait for that read to end. */
class FileRefreshQueue(private val pause: Preference<Boolean>? = null) {
    var foreground = false
        private set
    var suspended = pause?.value == true
        private set(value) {
            if (field != value) pause?.value = value
            field = value
        }
    private val waiting = mutableSetOf<Source>()
    val pending: Set<Source> get() = waiting.toSet()

    fun setForeground(value: Boolean) {
        if (value && !foreground) suspended = false
        foreground = value
        if (!value) waiting.clear()
    }

    fun suspend() {
        suspended = true
        waiting.clear()
    }

    fun resume() {
        suspended = false
    }

    fun discardPending() = waiting.clear()

    fun discardPending(id: Source) {
        waiting -= id
    }

    fun request(id: Source) {
        if (foreground && !suspended) waiting += id
    }

    fun take(ready: Boolean, busy: Boolean, blocked: Set<Source> = emptySet()): Set<Source> {
        if (!foreground || suspended || !ready || busy) return emptySet()
        val result = waiting - blocked
        waiting -= result
        return result
    }
}

/** What a provider reports without a download. A new value means the content may have changed. */
data class FileContentVersion(val modifiedAt: Long, val size: Long)

/** Decides whether a provider's notification needs a read. */
class FileContentChangeGate {
    private var acknowledged: FileContentVersion? = null
    private var observed: FileContentVersion? = null
    private var awaitingRead = false
    private var lastNotification: Double? = null
    private var retryAfter: Double? = null

    fun record(version: FileContentVersion?) {
        acknowledged = version
        if (version == null || version == observed) {
            observed = null
            awaitingRead = false
            retryAfter = null
        }
    }

    fun discardPendingRead() {
        if (!awaitingRead) return
        awaitingRead = false
        observed = null
        retryAfter = null
    }

    fun readFailed(now: Double = uptimeSeconds()) {
        if (!awaitingRead) return
        awaitingRead = false
        retryAfter = now + 1
    }

    fun shouldRefresh(version: FileContentVersion?, now: Double = uptimeSeconds()): Boolean {
        // Without a version only reading can tell; a notification never confirms any bytes.
        if (version == null) return true
        if (acknowledged == version) return false
        val previousNotification = lastNotification
        lastNotification = now
        if (observed == version) {
            if (awaitingRead) return false
            val retry = retryAfter
            if (retry != null && (now < retry || previousNotification != null && now - previousNotification < 1)) return false
        }
        observed = version
        awaitingRead = true
        retryAfter = null
        return true
    }
}

/** For a persisted pick, returns whether its removal was saved. May be called again after a failed removal. */
typealias SelectionCompletion = () -> Deferred<Boolean>?

/** Files the user picked while another operation runs. They come before any automatic check. */
class PendingFileSelections<Kind, Selection> {
    private class Pick<Selection>(val selection: Selection, val finished: SelectionCompletion) {
        var started = false
    }

    private val items = linkedMapOf<Kind, Pick<Selection>>()
    val isEmpty: Boolean get() = items.isEmpty()
    operator fun contains(kind: Kind): Boolean = kind in items

    fun append(selection: Selection, kind: Kind, finished: SelectionCompletion) {
        clear(kind)
        items[kind] = Pick(selection, finished)
    }

    fun take(busy: Boolean, blocked: (Kind) -> Boolean = { false }): Pair<Kind, Selection>? {
        if (busy) return null
        val (kind, pick) = items.entries.firstOrNull { !it.value.started && !blocked(it.key) } ?: return null
        pick.started = true
        return kind to pick.selection
    }

    /** Once the operation ends, only a pipeline retry can still save the selection. */
    fun finishIdle(active: (Kind) -> Boolean) {
        for (kind in items.filter { (kind, pick) -> pick.started && !active(kind) }.keys) clear(kind)
    }

    fun clearAll(): List<SelectionCompletion> {
        val completions = items.values.map { it.finished }
        items.clear()
        return completions
    }

    fun clear(kind: Kind) {
        items.remove(kind)?.finished?.invoke()
    }
}

/** Checks every requested file: one failure does not keep the others from being checked, and is reported at the end. */
object SelectedFileRefresher {
    fun refresh(requested: List<Source>, diagnostics: FileRefreshDiagnostics, check: () -> Unit, refresh: (Source) -> Unit) {
        var firstFailure: Throwable? = null
        for (source in requested) {
            check()
            diagnostics.record(Step.refreshStarted, source)
            try {
                refresh(source)
                check()
            } catch (error: Exception) {
                if (error === FilePipeline.Failure.cancelled || error === FilePipeline.Failure.stale) {
                    // Only stopping the whole operation stops the remaining files.
                    check()
                    diagnostics.record(Step.cancelled, source)
                } else if (FileOperationOutcome.isCancellation(error)) {
                    diagnostics.record(Step.cancelled, source)
                    throw error
                } else {
                    diagnostics.record(Step.refreshFailed, source)
                    check()
                }
                if (firstFailure == null) firstFailure = error
            }
        }
        firstFailure?.let { throw it }
    }
}
