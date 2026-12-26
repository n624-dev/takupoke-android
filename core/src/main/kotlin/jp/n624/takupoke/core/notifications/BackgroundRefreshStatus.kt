package jp.n624.takupoke.core.notifications

import java.time.Instant
import jp.n624.takupoke.core.common.InstantSerializer
import jp.n624.takupoke.core.l10n.tr
import kotlinx.serialization.Serializable

/**
 * What the app recorded about background updates. It holds times and fixed result kinds only:
 * no names, addresses, file names or contents.
 */
@Serializable
data class BackgroundRefreshDiagnostics(
    val reservation: Reservation? = null,
    @Serializable(with = InstantSerializer::class) val lastAttemptAt: Instant? = null,
    @Serializable(with = InstantSerializer::class) val lastScheduledAt: Instant? = null,
    /** When the last background run started. */
    @Serializable(with = InstantSerializer::class) val lastExecutionAt: Instant? = null,
    @Serializable(with = InstantSerializer::class) val lastExecutionFinishedAt: Instant? = null,
    val lastExecutionResult: Execution? = null,
    /** A scheduler error code. WorkManager has none, so this stays null on Android. */
    val lastErrorCode: Int? = null,
) {
    enum class Reservation { scheduled, unavailable, notPermitted, pendingLimit, otherFailure }

    /** How the last background run ended. */
    enum class Execution {
        /** Every check of the run finished. */
        completed,

        /** The app or system ended the run before the checks finished. */
        cancelled,

        /** The run checked nothing: the saved data could not be prepared. */
        skipped,
    }

    val executionTitle: String
        get() = if (lastExecutionAt == null) tr("記録なし") else when (lastExecutionResult) {
            Execution.completed -> tr("完了")
            Execution.cancelled -> tr("中断しました")
            Execution.skipped -> tr("実行できる状態でないため省略")
            null -> tr("実行中または終了を記録できませんでした")
        }
}

/** The short state on the status screen. */
enum class BackgroundRefreshState {
    scheduled, disabled, unavailable, notPermitted, pendingLimit, otherFailure, unknown;

    companion object {
        /**
         * @param deniedInSettings true only when the system reports that background work is restricted.
         * @param pending whether the system holds the work now; null while that is not known.
         */
        fun derive(record: BackgroundRefreshDiagnostics, deniedInSettings: Boolean, pending: Boolean?): BackgroundRefreshState {
            if (deniedInSettings) return disabled
            return when (record.reservation) {
                BackgroundRefreshDiagnostics.Reservation.unavailable -> unavailable
                BackgroundRefreshDiagnostics.Reservation.notPermitted -> notPermitted
                BackgroundRefreshDiagnostics.Reservation.pendingLimit -> pendingLimit
                BackgroundRefreshDiagnostics.Reservation.otherFailure -> otherFailure
                BackgroundRefreshDiagnostics.Reservation.scheduled, null -> if (pending == true) scheduled else unknown
            }
        }
    }
}
