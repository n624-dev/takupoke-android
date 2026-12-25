package jp.n624.takupoke.core.pdf

import jp.n624.takupoke.core.pdf.PDFParseError.Branch
import jp.n624.takupoke.core.pdf.PDFParseError.Code
import jp.n624.takupoke.core.pdf.PDFParseError.Stage

fun unsupportedText(branch: Branch) = PDFParseError(Code.unsupported, stage = Stage.characterMapping, branch = branch)

/**
 * The supported ToUnicode subset: one-byte or two-byte code spaces, bfchar and bfrange.
 * A missing or inherited map is never guessed.
 */
class PDF239UnicodeMap(val bytes: Int, val values: Map<Int, String>) {
    companion object {
        private const val maximumCodes = 65_536
        private val comment = Regex("%[^\\r\\n]*")
        private val token = Regex("<[^<>]*>|\\[|\\]|[^\\s<>\\[\\]]+")

        fun read(data: ByteArray, check: () -> Unit = {}): PDF239UnicodeMap {
            check()
            if (data.size > 2_000_000 || data.any { it < 0 }) throw unsupportedText(Branch.b325)
            return Parser(data.decodeToString().replace(comment, ""), check).read()
        }
    }

    private class Parser(source: String, private val check: () -> Unit) {
        private var work = 0
        private val tokens = token.findAll(source).map {
            consume()
            it.value
        }.toList()
        private var position = 0
        private val covered = BooleanArray(maximumCodes)
        private var byteCount: Int? = null
        private val values = mutableMapOf<Int, String>()

        private fun consume() {
            work += 1
            if (work % 128 == 0) check()
        }

        private fun next(): String {
            consume()
            return tokens.getOrNull(position++) ?: throw unsupportedText(Branch.b332)
        }

        fun read(): PDF239UnicodeMap {
            if ("usecmap" in tokens || "beginnotdefrange" in tokens || "beginnotdefchar" in tokens) {
                throw unsupportedText(Branch.b326)
            }
            while (position < tokens.size) {
                val section = next()
                if (section == "/WMode" && next() != "0") throw unsupportedText(Branch.b333)
                val entry: () -> Unit = when (section) {
                    "begincodespacerange" -> ::codeSpace
                    "beginbfchar" -> ::character
                    "beginbfrange" -> ::range
                    else -> continue
                }
                val count = tokens.getOrNull(position - 2)?.toIntOrNull()
                if (count == null || count !in 1..maximumCodes) throw unsupportedText(Branch.b334)
                repeat(count) { entry() }
                if (next() != section.replace("begin", "end")) throw unsupportedText(Branch.b340)
            }
            val bytes = byteCount
            if (bytes == null || values.isEmpty()) throw unsupportedText(Branch.b341)
            check()
            return PDF239UnicodeMap(bytes, values)
        }

        private fun codeSpace() {
            val low = hex(next())
            val high = hex(next())
            if (low.size !in 1..2 || high.size != low.size || (byteCount ?: low.size) != low.size) {
                throw unsupportedText(Branch.b335)
            }
            byteCount = low.size
            val codes = number(low)..number(high)
            if (codes.isEmpty()) throw unsupportedText(Branch.b336)
            for (code in codes) {
                consume()
                if (covered[code]) throw unsupportedText(Branch.b336)
                covered[code] = true
            }
        }

        private fun character() {
            val key = code(next())
            insert(key, hex(next()))
        }

        private fun range() {
            val low = code(next())
            val high = code(next())
            if (high < low) throw unsupportedText(Branch.b337)
            val destination = next()
            if (destination == "[") {
                for (key in low..high) insert(key, hex(next()))
                if (next() != "]") throw unsupportedText(Branch.b338)
                return
            }
            val bytes = hex(destination)
            for (key in low..high) {
                insert(key, bytes)
                if (key != high) increment(bytes)
            }
        }

        private fun increment(bytes: ByteArray) {
            for (index in bytes.indices.reversed()) {
                bytes[index]++
                if (bytes[index] != 0.toByte()) return
            }
            throw unsupportedText(Branch.b339)
        }

        private fun hex(value: String): ByteArray {
            if (!value.startsWith("<") || !value.endsWith(">")) throw unsupportedText(Branch.b327)
            val body = value.substring(1, value.length - 1).filterNot { it.isWhitespace() }
            if (body.isEmpty() || body.length % 2 != 0 || body.length > 128) throw unsupportedText(Branch.b328)
            if (body.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }) throw unsupportedText(Branch.b329)
            return ByteArray(body.length / 2) { body.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        }

        private fun number(bytes: ByteArray) = bytes.fold(0) { value, byte -> value * 256 + (byte.toInt() and 0xFF) }

        private fun code(value: String): Int {
            val bytes = hex(value)
            if (bytes.size != byteCount) throw unsupportedText(Branch.b330)
            return number(bytes)
        }

        private fun insert(key: Int, bytes: ByteArray) {
            consume()
            val text = if (bytes.size % 2 == 0) String(bytes, Charsets.UTF_16BE) else ""
            // Decoding replaces a broken surrogate, so a lossless round trip proves valid text.
            val valid = key !in values && covered[key] && text.isNotEmpty() &&
                text.toByteArray(Charsets.UTF_16BE).contentEquals(bytes) && text.codePoints().noneMatch(::isControl)
            if (!valid) throw unsupportedText(Branch.b331)
            values[key] = text
        }

        private fun isControl(codePoint: Int): Boolean {
            val type = Character.getType(codePoint)
            return type == Character.CONTROL.toInt() || type == Character.FORMAT.toInt()
        }
    }
}
