package jp.n624.takupoke.core.mapping

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

/** For distributed data. New fields of the server are ignored where the format allows them. */
internal val wireJson = Json { ignoreUnknownKeys = true }

/** The JSON library also reads the string "1" as a number; distributed data must contain a number. */
object WireInt : KSerializer<Int> {
    override val descriptor = PrimitiveSerialDescriptor("jp.n624.takupoke.WireInt", PrimitiveKind.INT)
    override fun serialize(encoder: Encoder, value: Int) = encoder.encodeInt(value)
    override fun deserialize(decoder: Decoder): Int = unquoted(decoder).intOrNull ?: throw SerializationException("Invalid number")
}

/** Like [WireInt], for `true` and `false`. */
object WireBoolean : KSerializer<Boolean> {
    override val descriptor = PrimitiveSerialDescriptor("jp.n624.takupoke.WireBoolean", PrimitiveKind.BOOLEAN)
    override fun serialize(encoder: Encoder, value: Boolean) = encoder.encodeBoolean(value)
    override fun deserialize(decoder: Decoder): Boolean =
        unquoted(decoder).booleanOrNull ?: throw SerializationException("Invalid boolean")
}

private fun unquoted(decoder: Decoder): JsonPrimitive {
    val value = (decoder as JsonDecoder).decodeJsonElement() as? JsonPrimitive
    return value?.takeUnless { it.isString } ?: throw SerializationException("Unquoted value expected")
}
