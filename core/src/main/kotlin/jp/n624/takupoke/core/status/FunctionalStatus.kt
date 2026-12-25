package jp.n624.takupoke.core.status

import java.time.Instant
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.status.StatusPresentation.Tone
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/** Refuses anything but an RFC 3339 date and time. */
object StatusDateSerializer : KSerializer<Instant> {
    override val descriptor = PrimitiveSerialDescriptor("StatusDate", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: Instant) = encoder.encodeString(value.toString())
    override fun deserialize(decoder: Decoder): Instant =
        ServiceStatusSnapshot.date(decoder.decodeString()) ?: throw SerializationException("Invalid date")
}

typealias StatusDate = @Serializable(StatusDateSerializer::class) Instant

/** The status a service publishes about its own features. The whole, each feature and the event data expire separately. */
@Serializable
data class FunctionalStatusSnapshot(
    val schemaVersion: Int,
    val service: String,
    val checkedAt: StatusDate,
    val validUntil: StatusDate,
    val features: List<Feature>,
    val data: Evidence? = null,
) {
    @Serializable
    data class Feature(
        val id: String,
        val state: String,
        val checkedAt: StatusDate,
        val validUntil: StatusDate,
        val lastSuccessfulAt: StatusDate? = null,
    ) {
        fun presentation(at: Instant): StatusPresentation {
            if (at < checkedAt || at >= validUntil) return unknown
            return when (state) {
                "ok" -> StatusPresentation(tr("利用可能"), Tone.good)
                "unavailable" -> StatusPresentation(tr("利用できません"), Tone.unavailable)
                else -> unknown
            }
        }

        companion object {
            fun title(id: String): String = when (id) {
                "events" -> tr("行事配信")
                "links" -> tr("リンク集")
                "mappings" -> tr("名称データ")
                "timetable-times" -> tr("授業時刻")
                "database" -> tr("認証データベース")
                "oidc" -> tr("認証設定と署名")
                else -> id
            }
        }
    }

    @Serializable
    data class EventVersion(
        val schoolYear: Int,
        val format: String,
        val dataVersion: String,
        val sourceState: String,
        val sourceCheckedAt: StatusDate? = null,
        val reviewState: String,
        val reviewCheckedAt: StatusDate? = null,
    )

    @Serializable
    data class EventEvidence(val checkedAt: StatusDate, val validUntil: StatusDate, val versions: List<EventVersion>)

    @Serializable
    data class Evidence(val events: EventEvidence? = null)

    /** The feature with this ID, or null when it is missing or listed twice. */
    fun feature(id: String): Feature? = features.singleOrNull { it.id == id }

    fun featurePresentation(id: String, at: Instant): StatusPresentation {
        if (at < checkedAt || at >= validUntil) return unknown
        return feature(id)?.presentation(at) ?: unknown
    }

    fun eventVersion(year: Int, format: String, at: Instant): EventVersion? {
        val events = data?.events ?: return null
        if (at < events.checkedAt || at >= events.validUntil) return null
        return events.versions.singleOrNull { it.schoolYear == year && it.format == format }
            ?.takeIf { versionPattern.matches(it.dataVersion) }
    }

    companion object {
        const val MAXIMUM_BYTES = 64 * 1024
        private val versionPattern = Regex("sha256-[0-9a-f]{64}")
        val unknown: StatusPresentation get() = StatusPresentation(tr("未確認"), Tone.unknown)

        fun decode(bytes: ByteArray, service: MonitoredService): FunctionalStatusSnapshot {
            if (bytes.size > MAXIMUM_BYTES) throw InvalidServiceStatusException()
            val result = decodeStatusJson(serializer(), bytes)
            val valid = result.schemaVersion == 1 && result.service == service.functionalID &&
                result.checkedAt < result.validUntil && result.features.size <= 32
            if (!valid) throw InvalidServiceStatusException()
            return result
        }
    }
}
