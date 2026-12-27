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

class FileCheckRunTest {
    private val start = Instant.parse("2032-04-05T00:00:00Z")
    private val operation = UUID.randomUUID()

    private fun run(vararg sources: Source, deferred: Set<Source> = emptySet()): FileCheckRun =
        FileCheckRun(sources = sources.toList(), deferred = deferred, startedAt = start)
            .adopt(sources.associateWith { FileCheckOperation(operation, start) })

    private fun status(
        stage: Stage,
        finished: Boolean = true,
        reason: Reason = Reason.manual,
        request: UUID = operation,
        startedAt: Instant = start.plusSeconds(1),
        sameContent: Boolean = false,
        waitingForWorker: Boolean = false,
    ) = FilePipeline.Status(
        id = UUID.randomUUID(), requestID = request, reason = reason, stage = stage, waitingForWorker = waitingForWorker,
        startedAt = startedAt, requestFinishedAt = start.plusSeconds(5).takeIf { finished }, sameContent = sameContent,
    )

    @Test
    fun progressCountsFinishedFilesAndNamesTheCurrentStep() {
        val run = run(Source.timetable, Source.changes).update(
            mapOf(Source.timetable to status(Stage.unchanged), Source.changes to status(Stage.acquiring, finished = false)),
        )
        assertFalse(run.isFinished)
        assertEquals("更新を確認中 — 1/2ファイル完了", run.progressTitle)
        assertEquals("${Source.changes.title}を取得中", run.progressDetail)
        assertNull(run.resultMessage)
    }

    @Test
    fun updatedReanalyzedAndUnchangedAreDistinguished() {
        val run = run(Source.timetable, Source.changes, Source.exam).update(
            mapOf(
                Source.timetable to status(Stage.succeeded), Source.changes to status(Stage.succeeded, sameContent = true),
                Source.exam to status(Stage.unchanged),
            ),
        )
        assertEquals(start.plusSeconds(5), run.finishedAt)
        assertEquals(
            "1ファイルを更新しました。1ファイルは変更がなく、解析結果を更新しました。ほか1ファイルに変更はありません。", run.resultMessage,
        )
        assertEquals(Tone.good, run.resultTone)
        val unchanged = run(Source.exam).update(mapOf(Source.exam to status(Stage.unchanged)))
        assertEquals("1ファイルを確認しました。変更はありません。", unchanged.resultMessage)
    }

    @Test
    fun partialFailureNamesTheFile() {
        val run = run(Source.timetable, Source.exam)
            .update(mapOf(Source.timetable to status(Stage.unchanged), Source.exam to status(Stage.timedOut)))
        assertEquals("ほか1ファイルに変更はありません。${Source.exam.title}は確認できませんでした。", run.resultMessage)
        assertEquals(Tone.attention, run.resultTone)
    }

    @Test
    fun olderAutomaticAndForeignStatusesAreNotThisRunsAnswer() {
        val others = listOf(
            status(Stage.succeeded, startedAt = start.minusSeconds(1)),
            status(Stage.succeeded, reason = Reason.automatic),
            status(Stage.succeeded, request = UUID.randomUUID()),
        )
        for (other in others) assertEquals(Outcome.Pending, run(Source.exam).update(mapOf(Source.exam to other)).outcome(Source.exam))
        val foreign = status(Stage.acquiring, false, Reason.selection, UUID.randomUUID())
        assertEquals(Outcome.Pending, run(Source.exam).update(mapOf(Source.exam to foreign)).outcome(Source.exam))
        val acquiring = status(Stage.acquiring, false, Reason.selection)
        val waiting = run(Source.exam).adopt(mapOf(Source.exam to FileCheckOperation(operation, start, selection = true)))
            .update(mapOf(Source.exam to acquiring))
        assertEquals(Outcome.Running(Stage.acquiring), waiting.outcome(Source.exam))
        assertFalse(waiting.isFinished)
        val accepted = status(Stage.succeeded, reason = Reason.selection).copy(acquiredThisAttempt = true)
        val replaced = waiting.update(mapOf(Source.exam to accepted))
        assertEquals(Outcome.Replaced, replaced.outcome(Source.exam))
        assertEquals(Tone.neutral, replaced.resultTone)
    }

    @Test
    fun onlyACommittedSelectionCanReplaceTheFile() {
        val source = Source.changes
        val selection = run(source).adopt(mapOf(source to FileCheckOperation(operation, start, selection = true)))
        for (stage in listOf(Stage.access, Stage.acquiring, Stage.parsing, Stage.timedOut, Stage.queued)) {
            val current = status(stage, finished = false, reason = Reason.selection)
            assertEquals(Outcome.Running(stage), selection.update(mapOf(source to current)).outcome(source))
        }
        for (stage in listOf(Stage.failed, Stage.cancelled, Stage.timedOut)) {
            val failed = status(stage, reason = Reason.selection)
            assertEquals(Outcome.WaitingForPrevious, selection.update(mapOf(source to failed)).outcome(source))
        }
        val saved = status(Stage.failed, reason = Reason.selection).copy(acquiredThisAttempt = true)
        assertEquals(Outcome.Replaced, selection.update(mapOf(source to saved)).outcome(source))
    }

    @Test
    fun waitingAndRetryingFilesKeepTheRunOpen() {
        val deferred = run(Source.timetable, deferred = setOf(Source.timetable))
        assertEquals(Outcome.WaitingForPrevious, deferred.outcome(Source.timetable))
        val retrying = deferred.update(mapOf(Source.timetable to status(Stage.failed, finished = false)))
        assertEquals("${Source.timetable.title}の再試行を待っています", retrying.progressDetail)
        val worker = deferred.update(mapOf(Source.timetable to status(Stage.timedOut, finished = false, waitingForWorker = true)))
        assertEquals("${Source.timetable.title}は前の処理の終了を待っています。", worker.progressDetail)
    }

    @Test
    fun cancellationCountsOnlyCheckedFiles() {
        val statuses = mapOf(Source.timetable to status(Stage.unchanged), Source.changes to status(Stage.failed))
        val run = FileCheckRun(sources = listOf(Source.timetable, Source.changes, Source.exam), startedAt = start)
            .adopt(statuses.mapValues { FileCheckOperation(operation, start) })
            .update(statuses).cancel(setOf(Source.exam), start.plusSeconds(9))
        assertTrue(run.isFinished)
        assertEquals("更新確認を中止しました。1/3ファイルの確認が完了しています。", run.resultMessage)
        // A running file reports its own end.
        val running = run(Source.exam).update(mapOf(Source.exam to status(Stage.parsing, finished = false)))
        assertFalse(running.cancel(setOf(Source.exam)).isFinished)
    }

    @Test
    fun aCancelledCheckCannotAdoptTheNextCheckAfterItsAnswerDisappears() {
        val source = Source.timetable
        val running = run(source).update(mapOf(source to status(Stage.acquiring, finished = false)))
        val stopped = running.cancel(setOf(source))
        val later = start.plusSeconds(2)
        val request = UUID.randomUUID()
        val operations = mapOf(source to FileCheckOperation(request, later))
        val success = mapOf(source to status(Stage.succeeded, request = request, startedAt = later))
        val first = stopped.adopt(operations).update(success, at = later)
        val second = FileCheckRun(sources = listOf(source), startedAt = later).adopt(operations).update(success)
        assertEquals(running.requests, first.requests)
        assertEquals(later, first.finishedAt)
        assertEquals(Outcome.Cancelled, first.outcome(source))
        assertEquals(Outcome.Updated, second.outcome(source))
        assertEquals(Outcome.Cancelled, stopped.update(emptyMap()).outcome(source))
    }

    @Test
    fun cancellationKeepsAnAdoptedAnswerEvenBeforeTheFirstProgressUpdate() {
        val source = Source.changes
        val stopped = run(source).cancel(setOf(source))
        assertEquals(Outcome.Unchanged, stopped.update(mapOf(source to status(Stage.unchanged))).outcome(source))
    }

    @Test
    fun cancellingACheckThatWaitsForAnUnresponsiveReadFinishesIt() {
        val source = Source.timetable
        val waiting = run(source).update(mapOf(source to status(Stage.recovering, finished = false)))
        assertEquals(Outcome.WaitingForPrevious, waiting.outcome(source))
        val stopped = waiting.cancel(setOf(source))
        assertTrue(stopped.isFinished)
        assertEquals(Outcome.Cancelled, stopped.outcome(source))
    }

    @Test
    fun filesWithoutAnyAnswerAreReportedAsNotChecked() {
        val run = run(Source.exam).finishRemaining()
        assertEquals("${Source.exam.title}は確認できませんでした。", run.resultMessage)
        assertTrue(FileCheckRun(sources = emptyList()).isFinished)
        assertNull(FileCheckRun(sources = emptyList()).resultMessage)
    }

    @Test
    fun onlyTheRunsOwnOperationsAreStopped() {
        val run = run(Source.timetable, Source.changes)
        val own = mapOf(Source.timetable to status(Stage.parsing, finished = false))
        assertEquals(
            listOf(Source.timetable, Source.changes), run.sourcesToStop(own, running = setOf(operation), active = setOf(Source.timetable)),
        )
        val foreign = mapOf(Source.timetable to status(Stage.parsing, finished = false, request = UUID.randomUUID()))
        assertEquals(emptyList(), run.sourcesToStop(foreign, running = emptySet(), active = setOf(Source.timetable)))
    }
}
