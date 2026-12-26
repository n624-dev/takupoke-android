package jp.n624.takupoke.core.materials

import java.util.concurrent.CancellationException
import java.util.stream.IntStream
import jp.n624.takupoke.core.changes.ChangeParseError
import jp.n624.takupoke.core.common.MemoryPreferences
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Source
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Step
import jp.n624.takupoke.core.pdf.PDFParseError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

class FileRefreshTest {
    private val diagnostics = FileRefreshDiagnostics()
    private val pair = listOf(Source.timetable, Source.changes)

    @Test fun firstFailureSurvivesAndOnlyWholeOperationCancellationStopsOtherSources() {
        val errors = listOf(PDFParseError(PDFParseError.Code.unsupported, page = 2), ChangeParseError(ChangeParseError.Code.defaultYear),
            MaterialError(MaterialError.Code.tooLarge), MaterialError(MaterialError.Code.accessExpired),
            FilePipeline.Failure.cancelled, FilePipeline.Failure.stale)
        for (error in errors) {
            val calls = mutableListOf<Source>()
            assertSame(error, assertFails {
                SelectedFileRefresher.refresh(pair, diagnostics, {}) {
                    calls += it
                    if (it == pair.first()) throw error
                    throw MaterialError(MaterialError.Code.invalidFile)
                }
            })
            assertEquals(pair, calls)
        }
        val cancellations = listOf(MaterialError(MaterialError.Code.cancelled), PDFParseError(PDFParseError.Code.cancelled),
            ChangeParseError(ChangeParseError.Code.cancelled), CancellationException())
        for (error in cancellations) for (requested in listOf(pair, pair.takeLast(1))) {
            val calls = mutableListOf<Source>()
            assertSame(error, assertFails {
                SelectedFileRefresher.refresh(requested, diagnostics, {}) {
                    calls += it
                    throw error
                }
            })
            assertEquals(requested.take(1), calls)
            assertEquals(Step.cancelled, diagnostics.snapshot.entries.last().step)
            assertEquals(requested.first(), diagnostics.snapshot.entries.last().source)
            calls.clear()
            assertSame(error, assertFails {
                SelectedFileRefresher.refresh(requested, diagnostics, { if (calls.isNotEmpty()) throw error }) { calls += it }
            })
            assertEquals(requested.take(1), calls)
        }
    }

    @Test fun pendingPicksKeepTheirOrderAndReleaseOnlyOnCompletionOrClear() {
        val picks = PendingFileSelections<Source, Int>()
        val released = mutableListOf<Source>()
        Source.entries.forEachIndexed { index, source -> picks.append(index, source) { released += source; null } }
        assertNull(picks.take(busy = true))
        Source.entries.forEachIndexed { index, source -> assertEquals(source to index, picks.take(busy = false)) }
        assertNull(picks.take(busy = false))
        assertTrue(released.isEmpty())
        picks.finishIdle { it != Source.timetable }
        assertEquals(listOf(Source.timetable), released)
        picks.clear(Source.changes)
        assertEquals(pair, released)
        picks.clearAll().forEach { it() }
        assertEquals(Source.entries.toList(), released)
        assertTrue(picks.isEmpty)
    }

    @Test fun busyQueuesCoalesceAndBackgroundOrPauseDropsLateWork() {
        val pause = MemoryPreferences().boolean("pause")
        val queue = FileRefreshQueue(pause)
        queue.setForeground(true)
        repeat(3) { pair.forEach(queue::request) }
        assertTrue(queue.take(ready = false, busy = false).isEmpty())
        assertTrue(queue.take(ready = true, busy = true).isEmpty())
        assertEquals(setOf(Source.changes), queue.take(true, false, setOf(Source.timetable)))
        assertEquals(setOf(Source.timetable), queue.take(true, false))
        assertTrue(queue.take(true, false).isEmpty())
        queue.request(Source.exam)
        queue.suspend()
        queue.request(Source.changes)
        queue.setForeground(true)
        assertTrue(FileRefreshQueue(pause).suspended)
        assertTrue(queue.pending.isEmpty())
        queue.resume()
        assertFalse(pause.value)
        assertTrue(queue.take(true, false).isEmpty())
        queue.request(Source.exam)
        queue.setForeground(false)
        queue.request(Source.changes)
        assertFalse(pause.value)
        queue.setForeground(true)
        assertTrue(queue.take(true, false).isEmpty())
        queue.suspend()
        queue.setForeground(false)
        queue.setForeground(true)
        assertFalse(queue.suspended)
        queue.request(Source.exam)
        assertEquals(setOf(Source.exam), queue.take(true, false))
    }

    @Test fun anOlderCopyCannotAcknowledgeANewerEdit() {
        val gate = FileContentChangeGate()
        val first = FileContentVersion(1, 10)
        val next = FileContentVersion(2, 10)
        gate.record(first)
        repeat(4) { assertFalse(gate.shouldRefresh(first, it.toDouble())) }
        assertTrue(gate.shouldRefresh(next, 4.0))
        gate.record(first)
        assertFalse(gate.shouldRefresh(next, 5.0))
        gate.readFailed(5.0)
        assertFalse(gate.shouldRefresh(next, 5.9))
        assertFalse(gate.shouldRefresh(next, 6.1))
        assertTrue(gate.shouldRefresh(next, 7.2))
        gate.record(next)
        assertFalse(gate.shouldRefresh(next, 8.0))
        assertTrue(gate.shouldRefresh(FileContentVersion(2, 11), 9.0))
        repeat(2) { assertTrue(gate.shouldRefresh(null, 10.0)) }
    }

    @Test fun boundedConcurrentDiagnosticsContainOnlyFixedFieldsAndElapsedTime() {
        var time = 100.0
        val trace = FileRefreshDiagnostics(64) { time }
        trace.record(Step.refreshStarted, Source.changes)
        time += 2.5
        trace.record(Step.hashSame, Source.changes)
        assertEquals(listOf(0, 2500), trace.snapshot.entries.map { it.elapsedMilliseconds })
        trace.clear()
        IntStream.range(0, 1000).parallel().forEach { trace.record(Step.metadataUnavailable, Source.changes) }
        val snapshot = trace.snapshot
        assertEquals(1000, snapshot.totalEntries)
        assertEquals(936, snapshot.omittedEntries)
        assertEquals((1..32).toList() + (969..1000).toList(), snapshot.entries.map { it.sequence })
        assertTrue(snapshot.entries.all { it.source == Source.changes && it.step == Step.metadataUnavailable })
        val entries = Json.parseToJsonElement(trace.report.substringAfter('\n')).jsonObject.getValue("entries").jsonArray
        assertEquals(64, entries.size)
        entries.forEach { assertEquals(setOf("sequence", "elapsedMilliseconds", "step", "source"), it.jsonObject.keys) }
    }

    @Test fun renamingTheSameDocumentDoesNotRestartObservation() {
        val grant = SourceGrant("content://example.invalid/A", "架空資料A.pdf")
        val source = SelectedFileSource(Source.exam, grant)
        assertEquals(source, SelectedFileSource(Source.exam, grant.copy(name = "架空資料B.pdf")))
        assertFalse(source == SelectedFileSource(Source.exam, grant.copy(bookmark = "content://example.invalid/B")))
    }

    @Test fun repeatedNotificationsPostponeRetryUntilOneQuietSecond() {
        val gate = FileContentChangeGate()
        val first = FileContentVersion(1, 10)
        val next = FileContentVersion(2, 10)
        gate.record(first)
        assertTrue(gate.shouldRefresh(next, 0.0))
        assertFalse(gate.shouldRefresh(next, 0.1))
        gate.readFailed(0.2)
        for (tick in 1..20) assertFalse(gate.shouldRefresh(next, tick / 10.0 + 0.2))
        assertTrue(gate.shouldRefresh(next, 3.3))
        gate.record(next)
        assertFalse(gate.shouldRefresh(next, 5.0))
    }

    @Test fun cancellationIsDistinctFromPermissionFormatAndStorageFailures() {
        for (error in listOf(MaterialError(MaterialError.Code.cancelled), CancellationException(),
            PDFParseError(PDFParseError.Code.cancelled), ChangeParseError(ChangeParseError.Code.cancelled))) {
            assertTrue(FileOperationOutcome.isCancellation(error))
        }
        for (error in listOf(MaterialError(MaterialError.Code.accessExpired), PDFParseError(PDFParseError.Code.unsupported),
            ChangeParseError(ChangeParseError.Code.storage))) {
            assertFalse(FileOperationOutcome.isCancellation(error))
        }
    }
}
