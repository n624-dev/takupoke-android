package jp.n624.takupoke.core.materials

import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Source
import jp.n624.takupoke.core.materials.SelectedFileMonitor.Registration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class SelectedFileMonitorTest {
    private val file = SelectedFileSource(Source.exam, "fictional")
    private val callbacks = mutableListOf<ObservationEvents>()
    private val delivered = mutableListOf<Source>()
    private val stopped = mutableListOf<SelectedFileSource>()

    private fun TestScope.monitor() = SelectedFileMonitor(backgroundScope, FileRefreshDiagnostics(), factory = { source, events ->
        object : SelectedFileObserving {
            override fun start() { callbacks += events }
            override fun stop() { stopped += source }
            override fun refreshCompleted() {}
        }
    }, changed = { delivered += it }).apply {
        update(listOf(file))
        setForeground(true)
    }

    private fun ObservationEvents.finish(success: Boolean = true) {
        registered(success)
        registrationEnded()
    }

    private fun TestScope.deliver() {
        advanceTimeBy(500)
        runCurrent()
    }

    @Test fun failedRegistrationRetriesWithoutAnotherInitialRefresh() = runTest {
        val monitor = monitor()
        val old = callbacks.single()
        old.finish(false)
        deliver()
        assertEquals(Registration.failed, monitor.registrations.value[file.id])
        assertEquals(listOf(file.id), delivered)
        monitor.update(listOf(file), setOf(file.id))
        assertEquals(2, callbacks.size)
        callbacks.last().finish()
        old.changed()
        old.registered(false)
        deliver()
        assertEquals(Registration.registered, monitor.registrations.value[file.id])
        assertEquals(listOf(file.id), delivered)
        repeat(3) { callbacks.last().changed() }
        deliver()
        assertEquals(listOf(file.id, file.id), delivered)
    }

    @Test fun timeoutOwnsOnlyItsWorkerAndRejectsLateCallbacks() = runTest {
        val monitor = monitor()
        val old = callbacks.single()
        val other = SelectedFileSource(Source.changes, "other")
        monitor.update(listOf(file, other))
        callbacks.last().finish()
        advanceTimeBy(30_000)
        runCurrent()
        assertEquals(listOf(file), stopped)
        assertEquals(setOf(file.id), monitor.blockedSources)
        assertEquals(Registration.timedOut, monitor.registrations.value[file.id])
        old.registered(true)
        old.changed()
        deliver()
        assertEquals(listOf(other.id), delivered)
        old.registrationEnded()
        runCurrent()
        assertTrue(monitor.blockedSources.isEmpty())
        assertEquals(listOf(other.id, file.id), delivered)
        assertEquals(Registration.timedOut, monitor.registrations.value[file.id])
    }

    @Test fun foregroundChecksOnceAndReselectionBackgroundAndSuspensionDiscardCallbacks() = runTest {
        val monitor = monitor()
        val old = callbacks.single()
        assertTrue(delivered.isEmpty())
        old.finish()
        deliver()
        repeat(3) { monitor.update(listOf(file)) }
        deliver()
        assertEquals(listOf(file.id), delivered)
        old.changed()
        runCurrent()
        val replacement = file.copy(bookmark = "new")
        monitor.update(listOf(replacement))
        old.changed()
        callbacks.last().finish()
        runCurrent()
        monitor.setForeground(false)
        callbacks.last().changed()
        deliver()
        assertEquals(listOf(file.id), delivered)
        monitor.setForeground(true)
        callbacks.last().finish()
        deliver()
        assertEquals(listOf(file.id, file.id), delivered)
        monitor.suspend()
        monitor.update(listOf(file))
        callbacks.last().changed()
        deliver()
        assertEquals(3, callbacks.size)
        assertEquals(listOf(file.id, file.id), delivered)
        monitor.resume()
        callbacks.last().finish()
        deliver()
        assertEquals(4, callbacks.size)
        assertEquals(List(3) { file.id }, delivered)
    }

    @Test fun backgroundDuringRegistrationPreventsLateStartOrRefresh() = runTest {
        val monitor = monitor()
        val old = callbacks.single()
        monitor.setForeground(false)
        assertEquals(listOf(file), stopped)
        assertEquals(setOf(file.id), monitor.blockedSources)
        old.finish()
        old.changed()
        deliver()
        assertTrue(monitor.blockedSources.isEmpty())
        assertEquals(Registration.stopped, monitor.registrations.value[file.id])
        assertEquals(1, callbacks.size)
        assertTrue(delivered.isEmpty())
        monitor.setForeground(true)
        assertEquals(2, callbacks.size)
        deliver()
        assertTrue(delivered.isEmpty())
        callbacks.last().finish()
        deliver()
        assertEquals(listOf(file.id), delivered)
    }
}
