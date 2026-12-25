package jp.n624.takupoke.core.mapping

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/**
 * One request per installed revision; callers cancel only their own wait, and the last one cancels the request.
 * Use it only on the single thread of [scope].
 */
class DistributedRevisionCoordinator(
    private val scope: CoroutineScope,
    private val minimumInterval: Double = 300.0,
    private val now: () -> Double = { System.nanoTime() / 1e9 },
) {
    private class Cached(val installed: String?, val result: MappingRevisionResult, val checkedAt: Double)

    private class Operation(val installed: String?) {
        val result = CompletableDeferred<MappingRevisionResult>()
        var job: Job? = null
        var waiters = 0
    }

    private var cached: Cached? = null
    private var owner: Operation? = null
    val pendingWaiterCount: Int get() = owner?.waiters ?: 0

    suspend fun value(
        installed: String?,
        force: Boolean,
        fetch: suspend () -> MappingRevisionResult,
    ): MappingRevisionResult {
        currentCoroutineContext().ensureActive()
        if (owner != null && owner?.installed != installed) reset()
        if (owner == null && !force) recent(installed)?.let { return it }
        val operation = owner ?: start(installed, fetch)
        operation.waiters += 1
        try {
            return operation.result.await()
        } finally {
            operation.waiters -= 1
            if (operation.waiters == 0 && owner === operation) {
                owner = null
                operation.job?.cancel()
            }
        }
    }

    private fun recent(installed: String?): MappingRevisionResult? {
        val saved = cached?.takeIf { it.installed == installed } ?: return null
        val elapsed = now() - saved.checkedAt
        return saved.result.takeIf { elapsed >= 0 && elapsed < minimumInterval }
    }

    private suspend fun start(installed: String?, fetch: suspend () -> MappingRevisionResult): Operation {
        val operation = Operation(installed)
        owner = operation
        // Keeps the caller's communication budget, but not its lifetime.
        operation.job = scope.launch(currentCoroutineContext().minusKey(Job)) {
            val result = runCatching { fetch() }
            if (owner !== operation) return@launch
            owner = null
            result.onSuccess {
                cached = Cached(installed, it, now())
                operation.result.complete(it)
            }.onFailure { operation.result.completeExceptionally(it) }
        }
        return operation
    }

    fun reset() {
        val operation = owner
        owner = null
        cached = null
        operation?.job?.cancel()
        operation?.result?.cancel(CancellationException("Reset"))
    }
}
