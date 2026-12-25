package jp.n624.takupoke.core.notifications

import java.time.Instant
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

internal object InstantMillisSerializer : KSerializer<Instant> {
    override val descriptor = PrimitiveSerialDescriptor("InstantMillis", PrimitiveKind.LONG)
    override fun serialize(encoder: Encoder, value: Instant) = encoder.encodeLong(value.toEpochMilli())
    override fun deserialize(decoder: Decoder): Instant = Instant.ofEpochMilli(decoder.decodeLong())
}

/**
 * What the app recorded about background updates. It holds times and fixed result kinds only:
 * no names, addresses, file names or contents.
 */
@Serializable
data class BackgroundRefreshDiagnostics(
    val reservation: Reservation? = null,
    @Serializable(with = InstantMillisSerializer::class) val lastAttemptAt: Instant? = null,
    @Serializable(with = InstantMillisSerializer::class) val lastScheduledAt: Instant? = null,
    /** When the last background run started. */
    @Serializable(with = InstantMillisSerializer::class) val lastExecutionAt: Instant? = null,
    @Serializable(with = InstantMillisSerializer::class) val lastExecutionFinishedAt: Instant? = null,
    val lastExecutionResult: Execution? = null,
    /** A scheduler error code. WorkManager has none, so this stays null on Android. */
    val lastErrorCode: Int? = null,
) {
    enum class Reservation { SCHEDULED, UNAVAILABLE, NOT_PERMITTED, PENDING_LIMIT, OTHER_FAILURE }

    /** How the last background run ended. */
    enum class Execution {
        /** Every check of the run finished. */
        COMPLETED,

        /** The system ended the run before the checks finished. */
        CANCELLED,

        /** The run checked nothing: the saved data could not be prepared. */
        SKIPPED,
    }
}

/** The short state on the status screen. */
enum class BackgroundRefreshState {
    SCHEDULED, DISABLED, UNAVAILABLE, NOT_PERMITTED, PENDING_LIMIT, OTHER_FAILURE, UNKNOWN;

    companion object {
        /**
         * @param deniedInSettings true only when the system reports that background work is restricted.
         * @param pending whether the system holds the work now; null while that is not known.
         */
        fun derive(record: BackgroundRefreshDiagnostics, deniedInSettings: Boolean, pending: Boolean?): BackgroundRefreshState {
            if (deniedInSettings) return DISABLED
            return when (record.reservation) {
                BackgroundRefreshDiagnostics.Reservation.UNAVAILABLE -> UNAVAILABLE
                BackgroundRefreshDiagnostics.Reservation.NOT_PERMITTED -> NOT_PERMITTED
                BackgroundRefreshDiagnostics.Reservation.PENDING_LIMIT -> PENDING_LIMIT
                BackgroundRefreshDiagnostics.Reservation.OTHER_FAILURE -> OTHER_FAILURE
                BackgroundRefreshDiagnostics.Reservation.SCHEDULED, null -> if (pending == true) SCHEDULED else UNKNOWN
            }
        }
    }
}
