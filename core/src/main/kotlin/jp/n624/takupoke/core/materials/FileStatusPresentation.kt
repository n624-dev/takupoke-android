package jp.n624.takupoke.core.materials

import jp.n624.takupoke.core.changes.ChangeParseError
import jp.n624.takupoke.core.changes.matches
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.materials.FilePipeline.Stage
import jp.n624.takupoke.core.pdf.PDFAnalysis
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.special.SpecialScheduleAvailability
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.status.DataUpdateState
import jp.n624.takupoke.core.status.StatusPresentation
import jp.n624.takupoke.core.status.StatusPresentation.Tone

/** How one selected file is summed up. A failed check never hides that an earlier result is still used. */
data class FileStatusPresentation(
    val status: StatusPresentation,
    val hasSavedAnalysis: Boolean,
    val updateState: DataUpdateState,
) {
    companion object {
        private fun make(title: String, tone: Tone, detail: String?, saved: Boolean, updateState: DataUpdateState) =
            FileStatusPresentation(StatusPresentation(title, tone, detail), saved, updateState)

        fun material(
            state: MaterialLibraryState,
            kind: MaterialKind,
            year: Int?,
            recoveryRejected: Boolean = false,
        ): FileStatusPresentation {
            val key = kind.rawValue
            val attempt = state.attempts[key]
            val record = state.record(kind) ?: return unselected(attempt, saved = false)
            val changes = state.changeAnalysis.takeIf { kind == MaterialKind.changes }
            val partial = changes?.isPartial == true
            // The previous edition was read, but nothing in it could be assigned to a class yet.
            val unresolved = changes?.hasOnlyUnresolvedTargets == true
            val saved: Boolean
            val current: Boolean
            val parseFailed: Boolean
            val parseCancelled: Boolean
            if (kind == MaterialKind.changes) {
                saved = changes != null && !unresolved
                current = changes?.matches(record, year) == true
                val failure = state.changeParseAttempt?.takeIf { it.matches(record.digest, year) }?.failure
                parseCancelled = failure?.code == ChangeParseError.Code.cancelled
                parseFailed = failure != null && !parseCancelled
            } else {
                val analysis = state.pdfAnalyses[key]
                saved = analysis != null
                current = analysis != null && analysis.sourceDigest == record.digest && analysis.version == PDFAnalysis.currentVersion(kind)
                val failure = state.pdfParseAttempts[key]?.failure
                parseCancelled = failure?.code == PDFParseError.Code.cancelled
                parseFailed = failure != null && !parseCancelled
            }
            fun choose(withSaved: String, withUnresolved: String, without: String): String =
                if (saved) withSaved else if (unresolved) withUnresolved else without

            val failedState = if (saved) DataUpdateState.failed else DataUpdateState.unavailable
            val confirmed = if (record.lastCheckedAt == null) DataUpdateState.unconfirmed else DataUpdateState.confirmed
            fun result(title: String, tone: Tone, updateState: DataUpdateState, detail: String? = null) =
                make(title, tone, detail, saved, updateState)

            return when {
                recoveryRejected -> result(tr("保存済み復旧結果を再検証できません"), Tone.attention, DataUpdateState.unavailable)
                attempt?.failedToAcquire == true -> result(
                    choose(tr("取得失敗（前回結果あり）"), tr("取得失敗（前回も対象クラス確認待ち）"), tr("取得失敗")),
                    Tone.attention, failedState, attempt.explanation,
                )
                parseFailed && current && kind == MaterialKind.changes -> result(
                    if (partial) tr("一部確認待ち（再解析は失敗）") else tr("解析済み（再解析は失敗）"), Tone.attention, failedState,
                )
                parseFailed -> result(
                    choose(tr("解析失敗（前回結果あり）"), tr("解析失敗（前回も対象クラス確認待ち）"), tr("解析失敗")),
                    Tone.attention, failedState,
                )
                attempt?.wasCancelled == true || parseCancelled -> result(
                    tr("確認・解析を中止しました"), Tone.neutral,
                    if (!saved) DataUpdateState.unavailable else if (current && !partial) confirmed else DataUpdateState.unconfirmed,
                    choose(
                        tr("保存済みの解析結果は保持しています。"), tr("保存済みの結果では対象クラスの確認が残っています。"),
                        tr("まだ正常な解析結果はありません。"),
                    ),
                )
                current && partial -> result(
                    tr("一部確認待ち"), Tone.attention, DataUpdateState.unconfirmed,
                    if (changes?.records?.isEmpty() == true) tr("現在の資料の対象クラスを確認中です。") else tr("確定済みの時間割変更を使用できます。"),
                )
                current -> result(tr("解析済み"), Tone.good, confirmed)
                else -> result(
                    choose(tr("未解析（前回結果あり）"), tr("未解析（前回も対象クラス確認待ち）"), tr("未解析")), Tone.attention, failedState,
                )
            }
        }

        fun special(
            availability: SpecialScheduleAvailability,
            kind: SpecialScheduleKind,
            recoveryRejected: Boolean = false,
        ): FileStatusPresentation {
            val saved = availability.records[kind] != null
            val attempt = availability.acquisitionAttempts[kind]
            val source = availability.sources[kind] ?: return unselected(attempt, saved)
            val current = availability.state(kind) == SpecialScheduleAvailability.State.current
            val failedState = if (saved) DataUpdateState.failed else DataUpdateState.unavailable
            val confirmed = if (source.lastCheckedAt == null) DataUpdateState.unconfirmed else DataUpdateState.confirmed
            fun result(title: String, tone: Tone, updateState: DataUpdateState, detail: String? = null) =
                make(title, tone, detail, saved, updateState)

            return when {
                recoveryRejected -> result(tr("保存済み復旧結果を再検証できません"), Tone.attention, DataUpdateState.unavailable)
                source.acquisitionFailure != null -> {
                    val code = MaterialError.knownDiagnostic(source.acquisitionFailure) ?: MaterialError.Code.unavailable
                    result(
                        if (saved) tr("更新確認失敗（前回結果あり）") else tr("更新確認失敗"), Tone.attention, failedState,
                        attempt?.problem?.message ?: code.localizedDescription,
                    )
                }
                source.failure?.code == PDFParseError.Code.cancelled -> result(
                    tr("解析を中止しました"), Tone.neutral,
                    if (!saved) DataUpdateState.unavailable else if (current) confirmed else DataUpdateState.unconfirmed,
                    if (saved) tr("保存済みの解析結果は保持しています。") else tr("まだ正常な解析結果はありません。"),
                )
                source.failure != null ->
                    result(if (saved) tr("解析失敗（前回結果あり）") else tr("解析失敗"), Tone.attention, failedState)
                source.grant == null -> result(tr("再選択が必要"), Tone.attention, failedState)
                current -> result(tr("解析済み"), Tone.good, confirmed)
                else -> result(if (saved) tr("未解析（前回結果あり）") else tr("未解析"), Tone.attention, failedState)
            }
        }

        private val AcquisitionAttempt.explanation: String? get() = problem?.message ?: userFailure

        private fun unselected(attempt: AcquisitionAttempt?, saved: Boolean): FileStatusPresentation = when {
            attempt?.failedToAcquire == true -> make(
                tr("取得できませんでした"), Tone.attention, attempt.explanation, saved,
                if (saved) DataUpdateState.failed else DataUpdateState.unavailable,
            )
            saved -> make(tr("前回の解析結果あり"), Tone.attention, null, true, DataUpdateState.failed)
            else -> make(tr("未選択"), Tone.neutral, null, false, DataUpdateState.unused)
        }
    }
}

val FilePipeline.Status.presentation: StatusPresentation
    get() {
        if (waitingForWorker) {
            val stopped = stage == Stage.cancelled
            return StatusPresentation(
                if (stopped) tr("中止しました・終了待ち") else tr("期限切れ・終了待ち"), if (stopped) Tone.neutral else Tone.attention,
                tr("同じファイルは旧処理の終了後に再取得できます。"),
            )
        }
        return when (stage) {
            Stage.queued -> StatusPresentation(tr("確認待ち"), Tone.checking)
            Stage.access -> StatusPresentation(tr("ファイルへのアクセス待ち"), Tone.checking)
            Stage.acquiring -> StatusPresentation(tr("ファイルを取得中"), Tone.checking)
            Stage.checkingDigest -> StatusPresentation(tr("内容の変更を確認中"), Tone.checking)
            Stage.parsing -> StatusPresentation(tr("ファイルを解析中"), Tone.checking)
            Stage.validating -> StatusPresentation(tr("解析結果を検証中"), Tone.checking)
            Stage.saving -> StatusPresentation(tr("解析結果を保存中"), Tone.checking)
            Stage.cancelled -> StatusPresentation(tr("確認を中止しました"), Tone.neutral)
            Stage.timedOut -> StatusPresentation(tr("更新確認が期限切れになりました"), Tone.attention, tr("再取得できます。"))
            Stage.recovering -> StatusPresentation(tr("旧処理の終了待ち"), Tone.neutral)
            Stage.failed -> StatusPresentation(tr("更新を確認できませんでした"), Tone.attention, acquisitionProblem?.message)
            Stage.succeeded, Stage.unchanged -> StatusPresentation(tr("更新確認済み"), Tone.good)
        }
    }
