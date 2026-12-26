package jp.n624.takupoke.android.pdf

import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSNumber
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.pdmodel.font.PDFont
import com.tom_roush.pdfbox.pdmodel.font.PDFontFactory
import com.tom_roush.pdfbox.pdmodel.font.PDType3Font
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.BitSet
import jp.n624.takupoke.core.pdf.PDF239TextFont
import jp.n624.takupoke.core.pdf.PDF239UnicodeMap
import jp.n624.takupoke.core.pdf.PDFDrawnCode
import jp.n624.takupoke.core.pdf.PDFDrawnFont
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.pdf.PDFParseError.Branch
import jp.n624.takupoke.core.pdf.PDFParseError.Code
import jp.n624.takupoke.core.pdf.isPDFBlank
import jp.n624.takupoke.core.pdf.unsupportedText
import kotlin.math.abs

internal fun COSDictionary.value(key: String): COSBase? = getDictionaryObject(COSName.getPDFName(key))
internal fun COSDictionary.name(key: String): String? = (value(key) as? COSName)?.name

/** The finite number of an entry; [fallback] stands in for a missing entry only. */
internal fun COSDictionary.number(key: String, fallback: Double? = null): Double {
    val value = value(key) ?: return fallback ?: throw unsupportedText(Branch.b287)
    return (value as? COSNumber)?.doubleValue()?.takeIf { it.isFinite() } ?: throw unsupportedText(Branch.b287)
}

/** All selected fonts stay cached for the page. Charge an entire range before expanding it. */
internal class FontWidthBudget {
    private var remaining = 131_072

    fun reserve(count: Int) {
        if (count > remaining) throw PDFParseError(Code.limit, branch = Branch.b303)
        remaining -= count
    }
}

/** Reads a timetable font from its dictionary: only explicit ToUnicode maps and widths are accepted. */
internal class StrictFontReader(private val font: COSDictionary, private val budget: FontWidthBudget, private val check: () -> Unit) {
    fun read(): PDF239TextFont {
        val stream = font.value("ToUnicode") as? COSStream ?: throw unsupportedText(Branch.b288)
        val mapping = PDF239UnicodeMap.read(contents(stream), check)
        val composite = font.name("Subtype") == "Type0"
        val metrics = if (composite) descendant(mapping) else font
        if (!composite && (font.name("Subtype") !in setOf("TrueType", "Type1") || mapping.bytes != 1)) {
            throw unsupportedText(Branch.b291)
        }
        val descriptor = metrics.value("FontDescriptor") as? COSDictionary ?: throw unsupportedText(Branch.b292)
        return PDF239TextFont(
            unicode = mapping.values,
            codeBytes = mapping.bytes,
            widths = if (composite) compositeWidths(metrics, mapping.values.keys) else simpleWidths(mapping),
            defaultWidth = if (composite) metrics.number("DW", 1000.0) else 0.0,
            ascent = descriptor.number("Ascent"),
            descent = descriptor.number("Descent"),
        )
    }

    private fun contents(stream: COSStream): ByteArray {
        try {
            val output = ByteArrayOutputStream()
            stream.createInputStream().use { input ->
                val buffer = ByteArray(16 * 1024)
                while (output.size() <= 2_000_000) {
                    check()
                    val count = input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                }
            }
            return output.toByteArray()
        } catch (_: IOException) {
            throw unsupportedText(Branch.b289)
        }
    }

    private fun descendant(mapping: PDF239UnicodeMap): COSDictionary {
        val descendants = font.value("DescendantFonts") as? COSArray
        val single = descendants?.takeIf { it.size() == 1 }?.getObject(0) as? COSDictionary
        val valid = font.name("Encoding") == "Identity-H" && mapping.bytes == 2 &&
            single?.name("Subtype") in setOf("CIDFontType0", "CIDFontType2")
        return single?.takeIf { valid } ?: throw unsupportedText(Branch.b290)
    }

    /** Checks the width of every code but keeps only the [mapped] ones: a drawn code without a character is rejected. */
    private fun compositeWidths(metrics: COSDictionary, mapped: Set<Int>): Map<Int, Double> {
        val array = metrics.value("W") ?: return emptyMap()
        if (array !is COSArray) throw unsupportedText(Branch.b299)
        if (array.size() > 200_000) throw PDFParseError(Code.limit, branch = Branch.b303)
        val widths = mutableMapOf<Int, Double>()
        val seen = BitSet()
        var count = 0
        var index = 0

        fun integer(): Int {
            val number = (if (index < array.size()) array.getObject(index) else null) as? COSNumber
            val value = number?.doubleValue()
            if (value == null || value !in 0.0..65_535.0 || value != Math.rint(value)) throw unsupportedText(Branch.b293)
            index += 1
            return value.toInt()
        }

        fun put(code: Int, width: Double) {
            if (count++ % 128 == 0) check()
            val valid = code in 0..65_535 && width.isFinite() && width >= 0
            if (!valid || seen.get(code)) throw unsupportedText(Branch.b294)
            seen.set(code)
            if (code in mapped) widths[code] = width
        }

        while (index < array.size()) {
            check()
            val first = integer()
            if (index >= array.size()) throw unsupportedText(Branch.b295)
            val list = array.getObject(index) as? COSArray
            if (list != null) {
                if (list.size() !in 1..65_536 - first) throw unsupportedText(Branch.b296)
                budget.reserve(list.size())
                for (offset in 0 until list.size()) {
                    put(first + offset, (list.getObject(offset) as? COSNumber)?.doubleValue() ?: throw unsupportedText(Branch.b297))
                }
            } else {
                val last = integer()
                val width = (if (index < array.size()) array.getObject(index) else null) as? COSNumber
                if (last < first || width == null) throw unsupportedText(Branch.b298)
                budget.reserve(last - first + 1)
                for (code in first..last) put(code, width.doubleValue())
            }
            index += 1
        }
        return widths
    }

    private fun simpleWidths(mapping: PDF239UnicodeMap): Map<Int, Double> {
        val first = font.number("FirstChar")
        val last = font.number("LastChar")
        val array = font.value("Widths") as? COSArray
        val whole = first == Math.rint(first) && last == Math.rint(last)
        val valid = whole && first >= 0 && last <= 255 && last >= first && array?.size() == (last - first + 1).toInt()
        if (!valid || array == null) throw unsupportedText(Branch.b300)
        val widths = (0 until array.size()).associate { index ->
            first.toInt() + index to ((array.getObject(index) as? COSNumber)?.doubleValue() ?: throw unsupportedText(Branch.b301))
        }
        if (!widths.keys.containsAll(mapping.values.keys)) throw unsupportedText(Branch.b302)
        return widths
    }
}

/** A font of a special schedule. PDFBox knows the predefined character maps and vertical writing. */
internal class LibraryFont(private val font: PDFont) : PDFDrawnFont {
    override val vertical: Boolean = font.isVertical
    override val ascent: Double
    override val descent: Double
    private val codes = mutableMapOf<Int, PDFDrawnCode>()

    init {
        // The glyph space of a Type 3 font is not in thousandths.
        if (font is PDType3Font) throw unsupportedText(Branch.b291)
        val descriptor = font.fontDescriptor
        val box = descriptor?.fontBoundingBox
        val heights = listOf(
            // Some producers write the descent as a positive number.
            descriptor?.let { it.ascent.toDouble() to -abs(it.descent.toDouble()) },
            box?.let { it.upperRightY.toDouble() to it.lowerLeftY.toDouble() },
        )
        val (top, bottom) = heights.firstOrNull { it != null && it.first.isFinite() && it.second.isFinite() && it.first > 0 }
            ?: throw unsupportedText(Branch.b292)
        ascent = top
        descent = minOf(bottom, 0.0)
    }

    override fun decode(bytes: ByteArray): List<PDFDrawnCode> {
        val input = ByteArrayInputStream(bytes)
        val result = mutableListOf<PDFDrawnCode>()
        while (input.available() > 0) {
            val before = input.available()
            val code = font.readCode(input)
            val length = before - input.available()
            if (length <= 0) throw unsupportedText(Branch.b316)
            // The same number can be a one-byte and a two-byte code.
            result += codes.getOrPut(code * 8 + length) { drawnCode(code, length) }
        }
        return result
    }

    private fun drawnCode(code: Int, length: Int) = PDFDrawnCode(
        text = font.toUnicode(code)?.takeIf(::isReadable),
        width = font.getWidth(code).toDouble(),
        wordSpace = length == 1 && code == 32,
        verticalAdvance = if (vertical) font.getDisplacement(code).y * 1000.0 else 0.0,
        left = if (vertical) font.getPositionVector(code).x * 1000.0 else 0.0,
    )

    private fun isReadable(text: String) =
        text.isPDFBlank() || text.none { it == '\uFFFD' || Character.isISOControl(it) }

    companion object {
        fun read(dictionary: COSDictionary) = LibraryFont(PDFontFactory.createFont(dictionary))
    }
}
