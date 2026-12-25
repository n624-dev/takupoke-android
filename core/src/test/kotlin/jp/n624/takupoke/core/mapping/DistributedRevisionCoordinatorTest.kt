package jp.n624.takupoke.core.mapping

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.fail

@OptIn(ExperimentalCoroutinesApi::class)
class DistributedRevisionCoordinatorTest {
    /** A request that waits until the test answers it. */
    private class RevisionGate {
        var calls = 0
        var cancelled = false
        private val answer = CompletableDeferred<MappingRevisionResult>()

        suspend fun fetch(): MappingRevisionResult {
            calls += 1
            try {
                return answer.await()
            } catch (error: CancellationException) {
                cancelled = true
                throw error
            }
        }

        fun complete(value: MappingRevisionResult) = answer.complete(value)
    }

    private fun available(name: String) = MappingRevisionResult.Available(name)
    private fun TestScope.coordinator() = DistributedRevisionCoordinator(backgroundScope)

    @Test fun revisionWorkCoalescesForcedCallerAndCancelsOnlyItsOwnWait() = runTest {
        val coordinator = coordinator()
        val gate = RevisionGate()
        val first = backgroundScope.async { coordinator.value("fictional-v1", force = false, gate::fetch) }
        runCurrent()
        val second = backgroundScope.async { coordinator.value("fictional-v1", force = true, gate::fetch) }
        runCurrent()
        assertEquals(2, coordinator.pendingWaiterCount)
        first.cancel()
        runCurrent()
        assertFailsWith<CancellationException> { first.await() }
        assertEquals(1, coordinator.pendingWaiterCount)
        assertEquals(1, gate.calls)
        gate.complete(available("fictional-v2"))
        assertEquals(available("fictional-v2"), second.await())
        assertEquals(0, coordinator.pendingWaiterCount)
    }

    @Test fun cancellingTheLaterWaiterStillLetsTheFirstAcceptItsResponse() = runTest {
        val coordinator = coordinator()
        val gate = RevisionGate()
        val first = backgroundScope.async { coordinator.value("fictional-v1", force = true, gate::fetch) }
        runCurrent()
        val later = backgroundScope.async { coordinator.value("fictional-v1", force = true, gate::fetch) }
        runCurrent()
        assertEquals(2, coordinator.pendingWaiterCount)
        later.cancel()
        runCurrent()
        assertFailsWith<CancellationException> { later.await() }
        assertEquals(1, coordinator.pendingWaiterCount)
        assertEquals(1, gate.calls)
        gate.complete(MappingRevisionResult.Unchanged)
        assertEquals(MappingRevisionResult.Unchanged, first.await())
    }

    @Test fun revisionTTLForceFailureAndInstalledRevisionUseTheSameCoordinator() = runTest {
        var time = 0.0
        var calls = 0
        val coordinator = DistributedRevisionCoordinator(backgroundScope, minimumInterval = 300.0, now = { time })
        suspend fun request(installed: String?, force: Boolean = false, fail: Boolean = false) = coordinator.value(installed, force) {
            calls += 1
            if (fail) throw MappingError.Unavailable()
            available("fictional-v2")
        }
        assertEquals(available("fictional-v2"), request(null))
        assertEquals(1, calls)
        time = 10.0
        request(null)
        assertEquals(1, calls)
        request(null, force = true)
        assertEquals(2, calls)
        time = 309.0
        request(null)
        assertEquals(2, calls)
        time = 310.0
        assertFailsWith<MappingError.Unavailable> { request(null, fail = true) }
        request(null)
        assertEquals(4, calls)
        request("fictional-v2")
        assertEquals(5, calls)
        coordinator.reset()
        request("fictional-v2")
        assertEquals(6, calls)
    }

    @Test fun lastRevisionWaiterCancellationCancelsOwnerAndCannotInstallLateSuccess() = runTest {
        val coordinator = coordinator()
        val gate = RevisionGate()
        val request = backgroundScope.async { coordinator.value(null, force = false, gate::fetch) }
        runCurrent()
        request.cancel()
        runCurrent()
        assertFailsWith<CancellationException> { request.await() }
        assertTrue(gate.cancelled)
        gate.complete(available("fictional-stale"))
        runCurrent()
        assertEquals(available("fictional-fresh"), coordinator.value(null, force = false) { available("fictional-fresh") })
    }

    @Test fun revisionResetRejectsOldGenerationWhileNewOwnerCompletes() = runTest {
        val coordinator = coordinator()
        val old = RevisionGate()
        val current = RevisionGate()
        val stale = backgroundScope.async { coordinator.value(null, force = false, old::fetch) }
        runCurrent()
        coordinator.reset()
        runCurrent()
        assertFailsWith<CancellationException> { stale.await() }
        val fresh = backgroundScope.async { coordinator.value(null, force = false, current::fetch) }
        runCurrent()
        old.complete(available("fictional-old"))
        current.complete(available("fictional-current"))
        assertEquals(available("fictional-current"), fresh.await())
        val cached = coordinator.value(null, force = false) { fail("current success was not cached") }
        assertEquals(available("fictional-current"), cached)
    }
}
