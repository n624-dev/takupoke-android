package jp.n624.takupoke.core.special

import java.time.Instant
import jp.n624.takupoke.core.common.InstantSerializer
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.materials.AcquisitionAttempt
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.materials.MaterialLibraryState
import jp.n624.takupoke.core.materials.SourceGrant
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.recovery.RecoveryJob
import jp.n624.takupoke.core.timetable.TimetableDaySchedule.DocumentNotice
import kotlinx.serialization.Serializable

@Serializable
data class SpecialScheduleRecord(
    val kind: SpecialScheduleKind,
    val originalName: String,
    val storedName: String,
    val byteCount: Int,
    val digest: String,
    @Serializable(with = InstantSerializer::class) val acquiredAt: Instant,
    val analysis: SpecialScheduleAnalysis,
    val failedUpgradeVersion: Int? = null,
)

@Serializable
data class SpecialScheduleSource(
    val kind: SpecialScheduleKind,
    val originalName: String,
    val storedName: String,
    val byteCount: Int,
    val digest: String,
    @Serializable(with = InstantSerializer::class) val acquiredAt: Instant,
    @Serializable(with = InstantSerializer::class) val lastAcquiredAt: Instant? = null,
    @Serializable(with = InstantSerializer::class) val lastCheckedAt: Instant? = null,
    val failure: PDFParseError? = null,
    val recoveryJob: RecoveryJob? = null,
    val attemptParserVersion: Int? = null,
    val acquisitionFailure: String? = null,
    val grant: SourceGrant? = null,
)

/**
 * Shared by Home and the week view. Missing analysis is distinct from a
 * document that was never selected; retained results remain visible with notice.
 */
data class SpecialScheduleAvailability(
    val ready: Boolean,
    val busy: Boolean,
    val failed: Boolean,
    val sources: Map<SpecialScheduleKind, SpecialScheduleSource>,
    val records: Map<SpecialScheduleKind, SpecialScheduleRecord>,
    val acquisitionAttempts: Map<SpecialScheduleKind, AcquisitionAttempt> = emptyMap(),
) {
    @Suppress("EnumEntryName")
    enum class State { loading, loadFailed, unselected, unanalysed, previous, current }

    val loadFailed: Boolean get() = !ready && !busy && failed

    fun state(kind: SpecialScheduleKind): State {
        if (!ready) return if (loadFailed) State.loadFailed else State.loading
        val record = records[kind]
        val source = sources[kind] ?: return if (record == null) State.unselected else State.previous
        if (record == null) return State.unanalysed
        val current = source.digest == record.digest && record.digest == record.analysis.sourceDigest &&
            record.analysis.version == SpecialScheduleAnalysis.parserVersion
        return if (current) State.current else State.previous
    }

    /** Returns an iOS text key; the caller passes it to `tr`. */
    fun analysisStatus(
        kind: SpecialScheduleKind,
        source: SpecialScheduleSource,
        recoveryRejected: Boolean = false,
    ): String {
        val record = records[kind]
        return when {
            recoveryRejected -> "保存済み復旧結果を再検証できません"
            source.acquisitionFailure != null -> if (record == null) "更新確認失敗" else "更新確認失敗（前回結果あり）"
            source.failure != null -> if (record == null) "解析失敗" else "解析失敗（前回結果あり）"
            record == null -> "未解析"
            record.digest == source.digest &&
                record.analysis.version == SpecialScheduleAnalysis.parserVersion -> "解析済み"
            else -> "未解析（前回結果あり）"
        }
    }

    fun message(kind: SpecialScheduleKind): String? {
        val notice = DocumentNotice.special(this, kind) ?: return null
        if (notice.cause == DocumentNotice.Cause.unselected) return null
        return notice.message(kind.title)
    }
}

fun MaterialLibraryState.scheduleWarning(kind: MaterialKind, changeSchoolYear: Int?): String? {
    val notice = DocumentNotice.material(this, kind, changeSchoolYear) ?: return null
    if (notice.cause == DocumentNotice.Cause.unselected) return null
    val nothingAcquired = record(kind) == null && notice.cause == DocumentNotice.Cause.acquisitionFailure &&
        !notice.hasPrevious && !notice.previousTargetsUnknown
    if (nothingAcquired) return tr("%@を取得できませんでした。ファイルを選び直してください。", kind.title)
    return notice.message(kind.title)
}

@Suppress("EnumEntryName")
enum class ScheduleLoadState {
    loading, failed, ready;

    companion object {
        operator fun invoke(ready: Boolean, busy: Boolean, failed: Boolean): ScheduleLoadState = when {
            ready -> ScheduleLoadState.ready
            failed && !busy -> ScheduleLoadState.failed
            else -> loading
        }
    }
}

/** An independent store that cannot be read gets its own warning and does not hide loaded lessons. */
data class HomeScheduleAvailability(
    val materials: ScheduleLoadState,
    val specials: ScheduleLoadState,
    val events: ScheduleLoadState,
) {
    val ready: Boolean get() = materials == ScheduleLoadState.ready
    val loadFailed: Boolean get() = materials == ScheduleLoadState.failed
}
