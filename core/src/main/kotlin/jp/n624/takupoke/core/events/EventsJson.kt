package jp.n624.takupoke.core.events

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.time.Instant

/**
 * Exact JSON types for the events API and its saved copies. The generated serializers accept quoted numbers,
 * and cannot tell a missing key from null.
 */
internal object EventsJson {
    class Malformed(message: String, cause: Throwable? = null) : Exception(message, cause)

    fun parse(data: ByteArray): JsonObject = try {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        objectOf(Json.parseToJsonElement(decoder.decode(ByteBuffer.wrap(data)).toString()))
    } catch (error: java.nio.charset.CharacterCodingException) {
        throw Malformed("Invalid UTF-8", error)
    } catch (error: IllegalArgumentException) {
        throw Malformed("Invalid JSON", error)
    }

    fun encode(value: JsonElement): ByteArray = value.toString().encodeToByteArray()

    fun objectOf(value: JsonElement?): JsonObject = value as? JsonObject ?: throw Malformed("Expected an object")

    fun arrayOf(value: JsonElement?): JsonArray = value as? JsonArray ?: throw Malformed("Expected an array")

    fun string(value: JsonElement?): String =
        (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw Malformed("Expected a string")

    fun int(value: JsonElement?): Int =
        (value as? JsonPrimitive)?.takeIf { !it.isString && integer.matches(it.content) }?.content?.toIntOrNull()
            ?: throw Malformed("Expected an integer")

    fun boolean(value: JsonElement?): Boolean = when ((value as? JsonPrimitive)?.takeIf { !it.isString }?.content) {
        "true" -> true
        "false" -> false
        else -> throw Malformed("Expected a boolean")
    }

    fun instant(value: JsonElement?): Instant = try {
        Instant.parse(string(value))
    } catch (error: java.time.format.DateTimeParseException) {
        throw Malformed("Expected a time", error)
    }

    fun <T> optional(value: JsonElement?, read: (JsonElement) -> T): T? =
        if (value == null || value is JsonNull) null else read(value)

    private val integer = Regex("-?(0|[1-9][0-9]*)")
}
