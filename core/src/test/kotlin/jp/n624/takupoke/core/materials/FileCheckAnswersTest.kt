package jp.n624.takupoke.core.materials

import java.time.Instant
import java.util.UUID
import jp.n624.takupoke.core.materials.FileCheckRun.Outcome
import jp.n624.takupoke.core.materials.FilePipeline.Reason
import jp.n624.takupoke.core.materials.FilePipeline.Stage
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Source
import jp.n624.takupoke.core.status.StatusPresentation.Tone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FileCheckAnswersTest {
    private val start = Instant.EPOCH
    private val first = Source.timetable
    private val second = Source.changes
    private val operations = Source.entries.associateWith { FileCheckOperation(UUID.randomUUID(), start) }
    private fun check(count: Int) = FileCheckRun(sources = Source.entries.take(count), startedAt = start).adopt(operations)
    private fun status(source: Source, stage: Stage = Stage.unchanged, end: Long? = 8) = FilePipeline.Status(
        UUID.randomUUID(), operations.getValue(source).id, Reason.manual, stage, startedAt = start,
        requestFinishedAt = end?.let(start::plusSeconds),
    )

    @Test fun progressAndPartialResultsCountEveryFileExactlyOnce() {
        val pending = check(3).update(mapOf(first to status(first), second to status(second, Stage.parsing, null)))
        assertEquals(listOf(first, second, Source.exam), pending.sources)
        assertEquals(1, pending.completedCount)
        assertEquals("更新を確認中 — 1/3ファイル完了", pending.progressTitle)
        assertEquals("時間割変更を読み取り中", pending.progressDetail)
        assertNull(pending.resultMessage)
        val failed = pending.update(mapOf(second to status(second, Stage.failed), Source.exam to status(Source.exam)))
        assertEquals("ほか2ファイルに変更はありません。時間割変更は確認できませんでした。", failed.resultMessage)
        assertEquals(Tone.attention, failed.resultTone)
        val missing = check(2).update(mapOf(first to status(first))).finishRemaining(start.plusSeconds(30))
        assertEquals(Outcome.Failed, missing.outcome(second))
        assertEquals(start.plusSeconds(30), missing.finishedAt)
        assertEquals("ほか1ファイルに変更はありません。時間割変更は確認できませんでした。", missing.resultMessage)
    }

    @Test fun unchangedAndReanalyzedFilesUseDifferentCounts() {
        val unchanged = check(2).update(mapOf(first to status(first, end = 4), second to status(second)))
        assertEquals(start.plusSeconds(8), unchanged.finishedAt)
        assertEquals("2ファイルを確認しました。変更はありません。", unchanged.resultMessage)
        assertEquals(Tone.good, unchanged.resultTone)
        val answers = mapOf(first to status(first, Stage.succeeded), second to status(second, Stage.succeeded).copy(sameContent = true))
        val partial = check(4).update(answers)
        val finished = partial.update(Source.entries.associateWith { status(it) })
        assertEquals(listOf(Outcome.Updated, Outcome.Reanalyzed, Outcome.Unchanged, Outcome.Unchanged), finished.sources.map(finished::outcome))
        assertEquals("1ファイルを更新しました。1ファイルは変更がなく、解析結果を更新しました。ほか2ファイルに変更はありません。", finished.resultMessage)
        val stopped = partial.update(emptyMap(), cancelled = true)
        assertEquals(Outcome.Cancelled, stopped.outcome(Source.examReturn))
        assertEquals("更新確認を中止しました。2/4ファイルの確認が完了しています。", stopped.resultMessage)
        assertEquals(Tone.neutral, stopped.resultTone)
    }

    @Test fun stoppingOneModelLeavesOtherFilesAndRunningWorkAlone() {
        val own = mapOf(first to status(first, Stage.parsing, null))
        val stopped = check(3).adopt(operations - second).update(own).cancel(setOf(first, second))
        assertEquals(listOf(Outcome.Running(Stage.parsing), Outcome.Cancelled, Outcome.Pending), stopped.sources.map(stopped::outcome))
        val done = stopped.update(mapOf(first to status(first, Stage.cancelled), Source.exam to status(Source.exam)))
        assertTrue(done.isFinished)
        assertEquals(Tone.neutral, done.resultTone)
        val run = check(2)
        val ids = operations.values.map { it.id }.toSet()
        assertEquals(listOf(first, second), run.sourcesToStop(own, ids, setOf(first)))
        assertEquals(listOf(first), run.sourcesToStop(own, emptySet(), setOf(first)))
        val foreign = mapOf(first to own.getValue(first).copy(requestID = UUID.randomUUID()))
        assertEquals(listOf(second), run.sourcesToStop(foreign, ids, setOf(first)))
    }

    @Test fun queuedAndRetryingFilesNameTheWaitForTheOtherWorker() {
        val run = FileCheckRun(sources = listOf(first, second), deferred = setOf(second), startedAt = start).adopt(operations)
        val queued = run.update(mapOf(first to status(first, Stage.queued, null)))
        assertEquals(Outcome.Running(Stage.queued), queued.outcome(first))
        assertEquals(Outcome.WaitingForPrevious, queued.outcome(second))
        assertEquals("通常時間割の確認を待っています\n時間割変更は前の処理の終了を待っています。", queued.progressDetail)
        val retry = queued.update(mapOf(first to status(first, Stage.timedOut, null),
            second to status(second, Stage.timedOut, null).copy(waitingForWorker = true)))
        assertEquals("通常時間割の再試行を待っています\n時間割変更は前の処理の終了を待っています。", retry.progressDetail)
        assertTrue(retry.update(mapOf(first to status(first), second to status(second))).isFinished)
    }

    @Test fun laterManualAndAutomaticChecksCannotReplaceAnEndedAnswer() {
        for (reason in listOf(Reason.manual, Reason.automatic)) {
            val operation = FileCheckOperation(UUID.randomUUID(), start)
            val run = check(1).adopt(mapOf(first to operation))
            val latest = mapOf(first to status(first, Stage.succeeded).copy(reason = reason))
            assertEquals(Outcome.Pending, run.update(latest).outcome(first))
            operation.result = status(first, end = 3).copy(requestID = operation.id)
            val ended = run.update(latest)
            assertEquals(Outcome.Unchanged, ended.outcome(first))
            assertEquals(start.plusSeconds(3), ended.finishedAt)
            assertEquals(ended, ended.adopt(operations).update(latest))
        }
    }

    @Test fun aQueuedSelectionMustCommitBeforeReplacingAnEarlierAnswer() {
        val pick = FileCheckOperation(UUID.randomUUID(), start, selection = true)
        val old = status(first, Stage.cancelled)
        val waiting = check(2).adopt(operations + (first to pick)).update(mapOf(first to old, second to status(second)))
        assertFalse(waiting.isFinished)
        val selection = old.copy(reason = Reason.selection, requestID = pick.id)
        val queued = waiting.update(mapOf(first to selection.copy(stage = Stage.queued, requestFinishedAt = null)))
        assertFalse(queued.isFinished)
        assertTrue(queued.sourcesToStop(mapOf(first to selection), setOf(pick.id), setOf(first)).isEmpty())
        for (stage in listOf(Stage.failed, Stage.cancelled, Stage.timedOut)) {
            val failed = queued.update(mapOf(first to selection.copy(stage = stage)))
            assertEquals(Outcome.WaitingForPrevious, failed.outcome(first))
            assertEquals(Outcome.Cancelled, failed.cancel(setOf(first)).outcome(first))
            assertEquals(Outcome.Unchanged, failed.adopt(operations).update(mapOf(first to status(first))).outcome(first))
        }
        for (stage in listOf(Stage.succeeded, Stage.failed)) {
            val done = queued.update(mapOf(first to selection.copy(stage = stage, acquiredThisAttempt = true)))
            assertEquals(Outcome.Replaced, done.outcome(first))
            assertEquals("1ファイルを確認しました。変更はありません。通常時間割は選び直したため、確認を取りやめました。", done.resultMessage)
            assertEquals(Tone.neutral, done.resultTone)
        }
    }
}
