@file:OptIn(ExperimentalSerializationApi::class)

package jp.n624.takupoke.core.pdf

import java.text.BreakIterator
import java.util.Locale
import kotlin.math.abs
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable

object PDFDisplayText {
    private val newlines = Regex("[\\u000A-\\u000D\\u0085\\u2028\\u2029]")

    /** Removes document line breaks for display, keeping the stored text intact. */
    fun continuous(value: String): String = newlines.replace(value, "")

    /** Keep each text node short without separating the parts of a printed character. */
    fun pageLines(value: String): List<String> = buildList {
        val maximumLength = 128
        val characters = BreakIterator.getCharacterInstance(Locale.ROOT)
        for (line in value.lineSequence()) {
            if (line.isBlank()) continue
            if (line.length > maximumLength) characters.setText(line)
            var start = 0
            while (line.length - start > maximumLength) {
                val limit = start + maximumLength
                val boundary = characters.preceding(limit + 1)
                // Fall back to a code point boundary if a single combining sequence exceeds the limit.
                val end = when {
                    boundary > start -> boundary
                    line[limit].isLowSurrogate() -> limit - 1
                    else -> limit
                }
                add(line.substring(start, end))
                start = end
            }
            add(line.substring(start))
        }
    }
}

/** Whitespace and newlines as Foundation defines them. */
fun isPDFSpace(codePoint: Int): Boolean =
    codePoint in 0x09..0x0D || codePoint == 0x20 || codePoint == 0x85 || codePoint == 0xA0 || codePoint == 0x1680 ||
        codePoint in 0x2000..0x200B || codePoint == 0x2028 || codePoint == 0x2029 || codePoint == 0x202F ||
        codePoint == 0x205F || codePoint == 0x3000

fun String.isPDFBlank(): Boolean = codePoints().allMatch(::isPDFSpace)

/** Coordinates are displayed page coordinates: top-left origin, after page rotation. */
@Serializable
data class PDFGlyph(
    val text: String,
    val x: Double,
    val y: Double,
    val width: Double,
    val height: Double,
    val sourceLine: Int? = null,
    val sourceOrder: Int? = null,
    /** A whole recognized line; it cannot be split or assigned by its centre. */
    val ocrLineAtom: Boolean? = null,
) {
    val cx: Double get() = x + width / 2
    val cy: Double get() = y + height / 2
}

@Serializable
data class PDFRule(val x1: Double, val y1: Double, val x2: Double, val y2: Double) {
    val horizontal: Boolean get() = abs(y1 - y2) < 0.2
    val vertical: Boolean get() = abs(x1 - x2) < 0.2
}

@Serializable
data class PDFArrow(val x: Double, val top: Double, val bottom: Double)

@Serializable
data class PDFBox(val left: Double, val top: Double, val right: Double, val bottom: Double)

@Serializable
data class PDFPageLayout(
    val width: Double,
    val height: Double,
    val glyphs: List<PDFGlyph>,
    val lines: List<PDFRule>,
    val arrows: List<PDFArrow>? = null,
    /** Non-rule fills seen by the recovery reader, in displayed coordinates. */
    val inkAreas: List<PDFBox> = emptyList(),
) {
    /** Relative table geometry alone does not prove that any text is displayed. */
    fun requireVisibleBounds(check: () -> Unit = {}) {
        fun inside(x: Double, y: Double) = x.isFinite() && y.isFinite() && x >= 0 && y >= 0 && x <= width && y <= height
        fun fail(branch: PDFParseError.Branch): Nothing =
            throw PDFParseError(PDFParseError.Code.unsupported, stage = PDFParseError.Stage.rasterInput, branch = branch)

        if (!width.isFinite() || !height.isFinite() || width <= 0 || height <= 0) fail(PDFParseError.Branch.b001)
        glyphs.forEachIndexed { index, glyph ->
            if (index % 128 == 0) check()
            val valid = glyph.width.isFinite() && glyph.height.isFinite() && glyph.width >= 0 && glyph.height >= 0 &&
                inside(glyph.x, glyph.y) && inside(glyph.x + glyph.width, glyph.y + glyph.height)
            if (!valid) fail(PDFParseError.Branch.b002)
        }
        lines.forEachIndexed { index, line ->
            if (index % 128 == 0) check()
            if (!inside(line.x1, line.y1) || !inside(line.x2, line.y2)) fail(PDFParseError.Branch.b003)
        }
    }
}

/**
 * A bounded, text-free snapshot of just the failing cell. Never include glyph text,
 * document names, digests, paths or the rest of the page in this type.
 */
@Serializable
data class PDFCellGeometryDiagnostic(
    val parserVersion: Int,
    val width: Double,
    val height: Double,
    val totalGlyphs: Int,
    val glyphs: List<Glyph>,
) {
    @Serializable
    data class Glyph(
        @EncodeDefault(EncodeDefault.Mode.NEVER) val line: Int? = null,
        @EncodeDefault(EncodeDefault.Mode.NEVER) val order: Int? = null,
        val x: Double,
        val y: Double,
        val width: Double,
        val height: Double,
    )

    companion object {
        const val maximumGlyphs = 256

        fun of(input: List<PDFGlyph>, box: PDFBox): PDFCellGeometryDiagnostic {
            // Cell-local ranks preserve comparisons without disclosing page offsets.
            fun ranks(values: List<Int?>) = values.filterNotNull().toSortedSet().withIndex().associate { it.value to it.index }
            val lines = ranks(input.map { it.sourceLine })
            val orders = ranks(input.map { it.sourceOrder })
            return PDFCellGeometryDiagnostic(
                parserVersion = PDFAnalysis.parserVersion,
                width = box.right - box.left,
                height = box.bottom - box.top,
                totalGlyphs = input.size,
                glyphs = input.take(maximumGlyphs).map {
                    Glyph(lines[it.sourceLine], orders[it.sourceOrder], it.x - box.left, it.y - box.top, it.width, it.height)
                },
            )
        }
    }
}
