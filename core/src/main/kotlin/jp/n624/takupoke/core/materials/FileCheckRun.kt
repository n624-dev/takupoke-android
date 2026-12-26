package jp.n624.takupoke.core.materials

import java.time.Instant
import java.util.UUID
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.materials.FilePipeline.Stage
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Source
import jp.n624.takupoke.core.status.StatusPresentation

/**
 * One update check of selected files that the user asked for. Its progress and result come from the pipeline's statuses
 * that started after it, so a later automatic check or another manual operation never rewrites them.
 *
 * @param sources in the order the files are listed on screen.
 * @param deferred files whose check waited for an earlier operation when the run started.
 * @param requests the check operations that worked on each file for this run. Only their statuses are its answer, and
 *   stopping the run stops only these.
 */
data class FileCheckRun(
    val id: UUID = UUID.randomUUID(),
    val sources: List<Source>,
    val deferred: Set<Source> = emptySet(),
    val startedAt: Instant = Instant.now(),
    val finishedAt: Instant? = startedAt.takeIf { sources.isEmpty() },
    val outcomes: Map<Source, Outcome> =
        sources.associateWith { if (it in deferred) Outcome.WaitingForPrevious else Outcome.Pending },
    val requests: Map<Source, List<UUID>> = emptyMap(),
    /** Only requests already adopted for these files can still answer. */
    val cancelledSources: Set<Source> = emptySet(),
) {
    sealed interface Outcome {
        /** Queued behind other files of this run. */
        data object Pending : Outcome

        /** An earlier operation on this file must finish first. */
        data object WaitingForPrevious : Outcome
        data class Running(val stage: Stage) : Outcome
        data object Unchanged : Outcome

        /** The file was the same, but its analysis was redone. */
        data object Reanalyzed : Outcome
        data object Updated : Outcome
        data object Failed : Outcome
        data object Cancelled : Outcome

        /** The file was selected again during the run. */
        data object Replaced : Outcome

        val isFinished: Boolean get() = this != Pending && this != WaitingForPrevious && this !is Running
        val isChecked: Boolean get() = this == Unchanged || this == Reanalyzed || this == Updated
    }

    val isFinished: Boolean get() = finishedAt != null
    val completedCount: Int get() = sources.count { outcome(it).isFinished }
    fun outcome(source: Source): Outcome = outcomes[source] ?: Outcome.Pending

    private val unfinished: List<Source> get() = sources.filter { !outcome(it).isFinished }

    /** Adds the check operations the models started for these files after the run began. */
    fun adopt(operations: Map<Source, FileCheckOperation>): FileCheckRun {
        if (isFinished) return this
        val added = requests.toMutableMap()
        for (source in unfinished) {
            if (source in cancelledSources) continue
            val operation = operations[source]?.takeIf { it.startedAt >= startedAt } ?: continue
            val known = added[source].orEmpty()
            if (operation.id !in known) added[source] = known + operation.id
        }
        return copy(requests = added)
    }

    fun update(
        statuses: Map<Source, FilePipeline.Status>,
        cancelled: Boolean = false,
        at: Instant = Instant.now(),
        singleFile: Boolean = false,
    ): FileCheckRun {
        if (isFinished) return this
        val stopped = if (cancelled) sources.toSet() else cancelledSources
        fun answer(source: Source) = statuses[source]?.takeIf {
            it.startedAt >= startedAt && when (it.reason) {
                FilePipeline.Reason.selection -> source !in stopped
                FilePipeline.Reason.manual -> it.requestID in requests[source].orEmpty()
                else -> false
            }
        }
        val next = outcomes.toMutableMap()
        for (source in unfinished) {
            val status = answer(source)
            when {
                status == null -> if (source in stopped) next[source] = Outcome.Cancelled
                status.reason == FilePipeline.Reason.selection -> next[source] = Outcome.Replaced
                // The detail screen can finish while the pipeline keeps the source reserved until the worker exits.
                singleFile && status.stage == Stage.cancelled && status.waitingForWorker -> next[source] = Outcome.Cancelled
                else -> next[source] = outcome(status)
            }
        }
        if (!sources.all { next.getValue(it).isFinished }) return copy(outcomes = next, cancelledSources = stopped)
        val end = sources.mapNotNull { answer(it)?.requestFinishedAt }.maxOrNull()
        return copy(outcomes = next, finishedAt = maxOf(end ?: at, startedAt))
    }

    /** Files that never started have no answer to wait for; running ones report their own end. */
    fun cancel(cancelledSources: Set<Source>, at: Instant = Instant.now()): FileCheckRun {
        if (isFinished) return this
        val next = outcomes.mapValues { (source, outcome) ->
            val waits = requests[source].isNullOrEmpty() || outcome == Outcome.WaitingForPrevious
            if (source in cancelledSources && !outcome.isFinished && waits) Outcome.Cancelled else outcome
        }
        val end = maxOf(at, startedAt).takeIf { next.values.all { it.isFinished } }
        return copy(outcomes = next, finishedAt = end, cancelledSources = this.cancelledSources + cancelledSources)
    }

    /** The models finished without an answer for these files, for example because the saved data could not be opened. */
    fun finishRemaining(at: Instant = Instant.now()): FileCheckRun {
        if (isFinished) return this
        val next = outcomes.mapValues { (source, outcome) ->
            when {
                outcome.isFinished -> outcome
                source in cancelledSources -> Outcome.Cancelled
                else -> Outcome.Failed
            }
        }
        return copy(outcomes = next, finishedAt = maxOf(at, startedAt))
    }

    /** The files to stop with this run: not those that wait in a queue or that another operation works on. */
    fun sourcesToStop(statuses: Map<Source, FilePipeline.Status>, running: Set<UUID>, active: Set<Source>): List<Source> =
        unfinished.filter { source ->
            val own = requests[source] ?: return@filter false
            val status = statuses[source]
            when {
                status != null && status.requestID in own -> status.requestFinishedAt == null
                source in active -> false
                else -> own.any { it in running }
            }
        }

    // Text

    val progressTitle: String get() = tr("更新を確認中 — %1\$lld/%2\$lldファイル完了", completedCount, sources.size)

    /** The steps being worked on, and the files that wait for an earlier operation. */
    val progressDetail: String?
        get() {
            val steps = sources.mapNotNull { source -> (outcome(source) as? Outcome.Running)?.let { step(it.stage, source.title) } }
            val waiting = sources.filter { outcome(it) == Outcome.WaitingForPrevious }
            val lines = if (waiting.isEmpty()) steps else steps + tr("%@は前の処理の終了を待っています。", titles(waiting))
            return lines.joinToString("\n").ifEmpty { null }
        }

    private fun step(stage: Stage, title: String): String = when (stage) {
        Stage.queued -> tr("%@の確認を待っています", title)
        Stage.access, Stage.acquiring -> tr("%@を取得中", title)
        Stage.checkingDigest -> tr("%@の変更を確認中", title)
        Stage.parsing, Stage.validating -> tr("%@を読み取り中", title)
        Stage.failed, Stage.timedOut -> tr("%@の再試行を待っています", title)
        Stage.cancelled -> tr("%@の中止を待っています", title)
        else -> tr("%@を保存中", title)
    }

    val resultMessage: String?
        get() {
            if (!isFinished || sources.isEmpty()) return null
            fun of(outcome: Outcome) = sources.filter { outcome(it) == outcome }
            if (of(Outcome.Cancelled).isNotEmpty()) {
                val checked = sources.count { outcome(it).isChecked }
                return tr("更新確認を中止しました。%1\$lld/%2\$lldファイルの確認が完了しています。", checked, sources.size)
            }
            val updated = of(Outcome.Updated).size
            val reanalyzed = of(Outcome.Reanalyzed).size
            val unchanged = of(Outcome.Unchanged).size
            val failed = of(Outcome.Failed)
            val replaced = of(Outcome.Replaced)
            val sentences = buildList {
                if (updated > 0) add(tr("%lldファイルを更新しました。", updated))
                if (reanalyzed > 0) add(tr("%lldファイルは変更がなく、解析結果を更新しました。", reanalyzed))
                if (unchanged > 0) {
                    val only = isEmpty() && failed.isEmpty()
                    add(if (only) tr("%lldファイルを確認しました。変更はありません。", unchanged) else tr("ほか%lldファイルに変更はありません。", unchanged))
                }
                if (failed.isNotEmpty()) add(tr("%@は確認できませんでした。", titles(failed)))
                if (replaced.isNotEmpty()) add(tr("%@は選び直したため、確認を取りやめました。", titles(replaced)))
            }
            return sentences.reduce { text, sentence -> tr("%1\$@%2\$@", text, sentence) }
        }

    val resultTone: StatusPresentation.Tone
        get() {
            val values = sources.map { outcome(it) }
            return when {
                Outcome.Failed in values -> StatusPresentation.Tone.attention
                Outcome.Cancelled in values || Outcome.Replaced in values -> StatusPresentation.Tone.neutral
                else -> StatusPresentation.Tone.good
            }
        }

    private fun titles(sources: List<Source>): String = sources.joinToString(tr("、")) { it.title }

    companion object {
        /** Retries keep the request open; only its final state is the answer. */
        fun outcome(status: FilePipeline.Status): Outcome = when {
            status.requestFinishedAt == null && (status.stage == Stage.recovering || status.waitingForWorker) -> Outcome.WaitingForPrevious
            status.requestFinishedAt == null -> Outcome.Running(status.stage)
            status.stage == Stage.unchanged -> Outcome.Unchanged
            status.stage == Stage.succeeded -> if (status.sameContent) Outcome.Reanalyzed else Outcome.Updated
            status.stage == Stage.cancelled -> Outcome.Cancelled
            else -> Outcome.Failed
        }
    }
}
