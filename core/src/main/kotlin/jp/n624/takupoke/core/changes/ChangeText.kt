package jp.n624.takupoke.core.changes

import java.security.MessageDigest
import java.text.Normalizer

// The parser follows the Foundation definitions of whitespace, byte length and equality, not those of the JVM.

internal fun isSpace(char: Char): Boolean =
    Character.isSpaceChar(char) || char in '\t'..'\r' || char == '\u0085' || char == '\u200B'

internal fun String.trimSpaces(): String = trim(::isSpace)

internal fun String.nfkc(): String = Normalizer.normalize(this, Normalizer.Form.NFKC)

/** Canonically equivalent texts have the same result. */
internal fun String.canonical(): String = Normalizer.normalize(this, Normalizer.Form.NFC)

internal fun String.asciiInt(): Int? =
    if (isNotEmpty() && removePrefix("-").removePrefix("+").all { it in '0'..'9' }) toIntOrNull() else null

internal val String.utf8Size: Int
    get() = sumOf { char ->
        when {
            char.code < 0x80 -> 1
            // Each half of a surrogate pair accounts for two of its four bytes.
            char.code < 0x800 || char.isSurrogate() -> 2
            else -> 3
        }.toInt()
    }

internal fun sha256(text: String): String =
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
        .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

/** Each part carries its length, so separators inside a part cannot collide. */
internal fun lengthFramed(parts: List<String>): String = parts.joinToString("") { "${it.utf8Size}:$it" }

internal fun List<String>.canonical(): List<String> = map { it.canonical() }
