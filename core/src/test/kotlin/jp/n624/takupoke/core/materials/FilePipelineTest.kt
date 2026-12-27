package jp.n624.takupoke.core.materials

import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.materials.FilePipeline.Failure
import jp.n624.takupoke.core.materials.FilePipeline.Reason
import jp.n624.takupoke.core.materials.FilePipeline.RequestResult
import jp.n624.takupoke.core.materials.FilePipeline.Stage
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Source
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

internal val testPeriod = SchoolDataPeriod(2032, 1)

internal fun ticket(source: Source, now: () -> Double = { 0.0 }) = FilePipeline.Ticket(
    source, Reason.manual, testPeriod, FilePipeline.Limits(), 0, null, FileRefreshDiagnostics(), { testPeriod }, now,
)

class FilePipelineTest {
    private companion object {
        val retryQueue = OwnerQueue("file-retry")
    }

    @Volatile private var time = 0.0
    private val pipeline = FilePipeline(FilePipeline.Limits(retryDelay = 0.0), currentPeriod = { testPeriod }, now = { time })
    private val source = Source.changes

    @Test fun overallLimitStillAppliesAfterProgress() {
        val job = ticket(source) { time }
        time += 29
        job.check()
        job.enter(Stage.acquiring)
        time += 59
        job.check()
        job.progress()
        time += 59
        job.check()
        job.enter(Stage.parsing)
        time += 93
        assertSame(Failure.timedOut, assertFailsWith<Failure> { job.check() })
        assertSame(Failure.timedOut, assertFailsWith<Failure> { job.beginCommit(testPeriod) })
    }

    @Test fun stageChangesAndProgressCannotReviveExpiredWork() {
        for ((stage, limit) in mapOf(Stage.access to 30.0, Stage.acquiring to 60.0, Stage.parsing to 120.0)) {
            val job = ticket(source) { time }
            job.enter(stage)
            time += limit
            job.progress()
            job.enter(Stage.validating)
            assertEquals(stage, job.stage)
            assertSame(Failure.timedOut, assertFailsWith<Failure> { job.check() })
            assertSame(Failure.timedOut, assertFailsWith<Failure> { job.beginCommit(testPeriod) })
        }
        val cancelled = ticket(source)
        assertTrue(cancelled.cancel())
        assertSame(Failure.cancelled, assertFailsWith<Failure> { cancelled.beginCommit(testPeriod) })
        assertSame(Failure.stale, assertFailsWith<Failure> { ticket(source).beginCommit(SchoolDataPeriod(2032, 2)) })
    }

    @Test fun committingKeepsExclusiveOwnershipEvenPastDeadlineAndReleasesAfterClearingPresentation() {
        for (clear in listOf(false, true)) {
            pipeline.run(source, Reason.manual, testPeriod, {}, work = { 7 }, cleanup = {}) { value, job ->
                assertEquals(7, value)
                job.beginCommit(testPeriod)
                time += 300
                assertFalse(job.cancel())
                job.check()
                assertEquals(Stage.saving, pipeline.snapshot[source]?.stage)
                if (clear) pipeline.clearStatuses(source)
                assertTrue(pipeline.isRecovering(source))
                assertSame(Failure.recovering, assertFailsWith<Failure> {
                    pipeline.run<Unit>(source, Reason.manual, testPeriod, {}, work = { fail() }, cleanup = {}) { _, _ -> fail() }
                })
            }
            assertFalse(pipeline.isRecovering(source))
            assertEquals(if (clear) null else Stage.succeeded, pipeline.snapshot[source]?.stage)
        }
    }

    @Test fun cancelledAdmissionAndOldIntentNeverStartTheProvider() {
        val intent = pipeline.intentSnapshot.getValue(source)
        assertSame(Failure.cancelled, assertFailsWith<Failure> {
            pipeline.run<Unit>(source, Reason.manual, testPeriod, { throw Failure.cancelled },
                work = { fail() }, cleanup = {}) { _, _ -> fail() }
        })
        pipeline.cancel(source)
        assertSame(Failure.stale, assertFailsWith<Failure> {
            pipeline.run<Unit>(source, Reason.selection, testPeriod, {}, expectedIntent = intent,
                work = { fail() }, cleanup = {}) { _, _ -> fail() }
        })
        assertTrue(pipeline.activeSources.isEmpty())
    }

    @Test fun onlyAcquisitionFailuresAreTransient() {
        for (stage in Stage.entries) {
            for (failure in listOf(Failure.timedOut, MaterialError(MaterialError.Code.providerReadFailed))) {
                assertEquals(stage == Stage.access || stage == Stage.acquiring, FilePipeline.isTransient(failure, stage))
            }
            assertFalse(FilePipeline.isTransient(MaterialError(MaterialError.Code.invalidFile), stage))
        }
    }

    @Test fun twoRetriesHaveOneCommitAndOneCleanupOrEndAtTheThirdFailure() {
        for (succeeds in listOf(true, false)) {
            val attempts = AtomicInteger()
            val commits = mutableListOf<Int>()
            val cleanups = AtomicInteger()
            val done = CountDownLatch(1)
            val problem = MaterialError(MaterialError.Code.providerReadFailed)
            assertSame(problem, assertFailsWith<MaterialError> {
                pipeline.run(source, Reason.manual, testPeriod, {}, work = {
                    if (attempts.incrementAndGet() <= 2 || !succeeds) throw problem
                    42
                }, cleanup = {
                    cleanups.incrementAndGet()
                    done.countDown()
                }, retryQueue = retryQueue) { value, job ->
                    job.beginCommit(testPeriod)
                    commits += value
                }
            })
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertEquals(3, attempts.get())
            assertEquals(1, cleanups.get())
            assertEquals(if (succeeds) listOf(42) else emptyList(), commits)
            val status = pipeline.observation.completed.getValue(source)
            assertEquals(2, status.attempt)
            assertEquals(if (succeeds) Stage.succeeded else Stage.failed, status.stage)
            assertFalse(pipeline.isRecovering(source))
        }
    }

    @Test fun oneResultWaitsForBothSourcesAndOnlyCommittedReadsCanRestartMonitoring() {
        val request = UUID.randomUUID()
        val both = setOf(source, Source.timetable)
        pipeline.run(source, Reason.manual, testPeriod, {}, work = {}, cleanup = {}, requestID = request) { _, job ->
            job.beginCommit(testPeriod)
        }
        val first = pipeline.observation
        assertEquals(RequestResult.Succeeded, first.result(request, setOf(source)))
        assertNull(first.result(request, both))
        val error = MaterialError(MaterialError.Code.invalidFile)
        assertSame(error, assertFailsWith<MaterialError> {
            pipeline.run(Source.timetable, Reason.manual, testPeriod, {}, work = { it.acquired() },
                cleanup = {}, requestID = request) { _, job ->
                job.beginCommit(testPeriod)
                job.didCommit()
                throw error
            }
        })
        val terminal = pipeline.observation
        assertEquals(RequestResult.Failed(error.localizedDescription), terminal.result(request, both))
        assertNull(terminal.result(UUID.randomUUID(), both))
        assertNull(terminal.restricting(setOf(source)).result(request, both))
        val handled = mutableMapOf<Source, UUID>()
        assertEquals(setOf(Source.timetable), FilePipeline.claimMonitorRegistrations(terminal.completed, handled))
        assertTrue(FilePipeline.claimMonitorRegistrations(terminal.completed, handled).isEmpty())
    }

    @Test fun cancellingAtRetryAdmissionOrExpiringWhileQueuedNeverStartsAnotherRead() {
        for (expire in listOf(false, true)) {
            val owner = OwnerQueue("blocked-owner")
            val release = CountDownLatch(1)
            val cleaned = CountDownLatch(1)
            val reads = AtomicInteger()
            if (expire) owner.async { release.await() }
            try {
                assertFailsWith<MaterialError> {
                    pipeline.run<Unit>(source, Reason.manual, testPeriod, {},
                        registerCancellation = { if (it.attempt == 1) pipeline.cancel(source) },
                        work = {
                            reads.incrementAndGet()
                            throw MaterialError(MaterialError.Code.providerReadFailed)
                        }, cleanup = { cleaned.countDown() }, retryQueue = owner,
                    ) { _, _ -> fail() }
                }
                if (expire) {
                    assertEquals(Stage.queued, pipeline.snapshot[source]?.stage)
                    time += 240
                    assertEquals(Stage.timedOut, pipeline.observation.completed[source]?.stage)
                }
                assertTrue(cleaned.await(5, TimeUnit.SECONDS))
                assertFalse(pipeline.isRecovering(source))
                assertEquals(if (expire) Stage.timedOut else Stage.cancelled, pipeline.snapshot[source]?.stage)
            } finally {
                release.countDown()
            }
            val drained = CountDownLatch(1)
            owner.async { drained.countDown() }
            assertTrue(drained.await(5, TimeUnit.SECONDS))
            assertEquals(1, reads.get())
        }
    }

    @Test fun anExpiredBlockedReaderCannotPublishOrPreventOtherSourcesFromFinishing() {
        for (blocked in Source.entries) {
            val release = CountDownLatch(1)
            val cleaned = CountDownLatch(1)
            val entered = CountDownLatch(1)
            val commits = mutableListOf<Source>()
            val result = CompletableFuture.supplyAsync {
                runCatching {
                    pipeline.run(blocked, Reason.manual, testPeriod, {}, work = {
                        entered.countDown()
                        release.await()
                        1
                    }, cleanup = { cleaned.countDown() }) { _, _ -> commits += blocked }
                }.exceptionOrNull()
            }
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                time += 30
                assertSame(Failure.timedOut, result.get(5, TimeUnit.SECONDS))
                assertTrue(pipeline.isRecovering(blocked))
                val status = pipeline.snapshot.getValue(blocked)
                assertEquals(Stage.timedOut, status.stage)
                assertTrue(status.waitingForWorker)
                assertSame(Failure.recovering, assertFailsWith<Failure> {
                    pipeline.run<Unit>(blocked, Reason.manual, testPeriod, {}, work = { fail() }, cleanup = {}) { _, _ -> fail() }
                })
                val other = Source.entries.first { it != blocked }
                pipeline.run(other, Reason.manual, testPeriod, {}, work = { 7 }, cleanup = {}) { value, job ->
                    job.beginCommit(testPeriod)
                    assertEquals(7, value)
                    commits += other
                }
                assertEquals(listOf(other), commits)
            } finally {
                release.countDown()
            }
            assertTrue(cleaned.await(5, TimeUnit.SECONDS))
            assertEquals(Stage.timedOut, pipeline.observation.completed[blocked]?.stage)
            assertFalse(pipeline.isRecovering(blocked))
            assertFalse(blocked in commits)
        }
    }

    @Test fun aCommittedRetryCanRestoreMonitoringEvenWhenParsingFails() {
        for (file in Source.entries) {
            val done = CountDownLatch(1)
            val problem = MaterialError(MaterialError.Code.providerReadFailed)
            assertSame(problem, assertFailsWith<MaterialError> {
                pipeline.run(file, Reason.automatic, testPeriod, {}, work = { job ->
                    if (job.attempt == 0) throw problem
                    job.acquired()
                    job.enter(Stage.parsing)
                }, cleanup = { done.countDown() }, retryQueue = retryQueue) { _, job ->
                    job.beginCommit(testPeriod)
                    job.didCommit()
                    throw problem
                }
            })
            assertTrue(done.await(5, TimeUnit.SECONDS))
            val status = pipeline.observation.completed.getValue(file)
            assertEquals(1, status.attempt)
            assertEquals(Stage.failed, status.stage)
            assertTrue(status.canRetryMonitorRegistration)
            for (stage in listOf(Stage.checkingDigest, Stage.parsing, Stage.validating, Stage.saving)) {
                assertSame(problem, assertFailsWith<MaterialError> {
                    pipeline.run<Unit>(file, Reason.manual, testPeriod, {}, work = {
                        it.enter(stage)
                        throw problem
                    }, cleanup = {}, retryQueue = retryQueue) { _, _ -> fail() }
                })
                val failed = pipeline.observation.completed.getValue(file)
                assertEquals(0, failed.attempt)
                assertEquals(Stage.failed, failed.stage)
                assertFalse(failed.canRetryMonitorRegistration)
                assertFalse(pipeline.isRecovering(file))
            }
        }
    }
}
