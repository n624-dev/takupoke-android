package jp.n624.takupoke.core.common

import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeParseException
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json

/** For this app's own saved values. Values from a server use a decoder of their own area. */
val storageJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
}

/** `yyyy-MM-dd`. Also usable as a map key. */
object LocalDateSerializer : KSerializer<LocalDate> {
    override val descriptor = PrimitiveSerialDescriptor("jp.n624.takupoke.LocalDate", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: LocalDate) = encoder.encodeString(value.iso8601)
    override fun deserialize(decoder: Decoder): LocalDate =
        SchoolDate(iso8601 = decoder.decodeString()) ?: throw SerializationException("Invalid date")
}

/** ISO 8601 in UTC, for example `2033-04-01T00:00:00Z`. */
object InstantSerializer : KSerializer<Instant> {
    override val descriptor = PrimitiveSerialDescriptor("jp.n624.takupoke.Instant", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: Instant) = encoder.encodeString(value.toString())
    override fun deserialize(decoder: Decoder): Instant = try {
        Instant.parse(decoder.decodeString())
    } catch (error: DateTimeParseException) {
        throw SerializationException("Invalid instant", error)
    }
}
