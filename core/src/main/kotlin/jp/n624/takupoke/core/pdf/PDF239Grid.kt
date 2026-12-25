package jp.n624.takupoke.core.pdf

import jp.n624.takupoke.core.pdf.PDFParseError.Branch
import jp.n624.takupoke.core.pdf.PDFParseError.Code
import jp.n624.takupoke.core.pdf.PDFParseError.Stage
import kotlin.math.abs

/** Table cells of a page, with the conditions of the live parser. Recovery has its own grid. */
class PDF239Grid(val page: PDFPageLayout) {
    private fun verticals(y: Double) = page.lines.filter { it.vertical && it.y1 - 0.8 <= y && y <= it.y2 + 0.8 }.map { it.x1 }
    private fun horizontals(x: Double) = page.lines.filter { it.horizontal && it.x1 - 0.8 <= x && x <= it.x2 + 0.8 }.map { it.y1 }
    private fun List<Double>.before(value: Double) = filter { it < value - 0.5 }.maxOrNull()
    private fun List<Double>.after(value: Double) = filter { it > value + 0.5 }.minOrNull()

    fun column(x: Double, y: Double): PDFBox {
        val edges = verticals(y)
        val left = edges.before(x)
        val right = edges.after(x)
        if (left == null || right == null) throw PDFParseError(Code.unsupported, stage = Stage.gridColumn, branch = Branch.b360)
        return PDFBox(left, 0.0, right, page.height)
    }

    fun box(x: Double, y: Double): PDFBox {
        val columns = verticals(y)
        val rows = horizontals(x)
        val left = columns.before(x)
        val right = columns.after(x)
        val top = rows.before(y)
        val bottom = rows.after(y)
        if (left == null || right == null || top == null || bottom == null) {
            throw PDFParseError(Code.unsupported, stage = Stage.gridCell, branch = Branch.b358)
        }
        return PDFBox(left, top, right, bottom)
    }

    fun glyphs(box: PDFBox): List<PDFGlyph> = page.glyphs.filter {
        box.left + 0.3 < it.cx && it.cx < box.right - 0.3 && box.top + 0.3 < it.cy && it.cy < box.bottom - 0.3
    }

    fun text(box: PDFBox): List<String> = contentRows(glyphs(box)).map { it.text() }

    /** One visual line may arrive as several disjoint pieces of drawn text. */
    fun timetableText(box: PDFBox): List<String> = timetableRows(box).map { it.text() }

    fun timetableRows(box: PDFBox): List<List<PDFGlyph>> {
        val input = glyphs(box)
        if (input.sumOf { it.text.encodeToByteArray().size } > 4096) throw PDFParseError(Code.limit, branch = Branch.b356)
        val rows = contentRows(input)
        if (input.none { it.sourceLine != null }) return rows
        // contentRows already resolved the vertical order from whole lines: the ascenders
        // of a later line can start above the previous line.
        val bands = mutableListOf<MutableList<Fragment>>()
        for (fragment in rows.map { Fragment(it) }) {
            val aligned = bands.filter { band ->
                band.all { abs(it.top - fragment.top) <= 0.35 && abs(it.bottom - fragment.bottom) <= 0.35 }
            }
            if (aligned.size > 1) throw PDFParseError(Code.ambiguous, stage = Stage.fragmentAlignment, branch = Branch.b355)
            val band = aligned.firstOrNull()
            if (band == null) {
                bands += mutableListOf(fragment)
                continue
            }
            val ordered = band.all { if (it.left < fragment.left) it.precedes(fragment) else fragment.precedes(it) }
            if (!ordered) throw PDFParseError(Code.ambiguous, stage = Stage.fragmentOverlap, branch = Branch.b354)
            band += fragment
        }
        return bands.map { band -> band.sortedBy { it.left }.flatMap { it.glyphs } }
    }

    private class Fragment(val glyphs: List<PDFGlyph>) {
        private val bounds = glyphs.bounds()
        val left get() = bounds.left
        val top get() = bounds.top
        val bottom get() = bounds.bottom

        fun precedes(next: Fragment): Boolean {
            if (bounds.right <= next.left + 0.1) return true
            // Allow an overhang at the boundary only when both the text order and the
            // boundary glyphs advance left to right. Never order overprinted fragments.
            val end = glyphs.last()
            val start = next.glyphs.first()
            return left < next.left && bounds.right < next.bounds.right &&
                requireNotNull(end.sourceOrder) < requireNotNull(start.sourceOrder) &&
                end.x < start.x && end.x + end.width < start.x + start.width
        }
    }

    companion object {
        fun rows(glyphs: List<PDFGlyph>): List<List<PDFGlyph>> {
            val rows = mutableListOf<MutableList<PDFGlyph>>()
            for (glyph in glyphs.sortedBy { it.cy }) {
                val last = rows.lastOrNull()
                if (last != null && abs(last.first().cy - glyph.cy) <= 2) last += glyph else rows += mutableListOf(glyph)
            }
            return rows.map { row -> row.sortedBy { it.cx } }
        }

        /** Cell content follows the drawn text, not glyph centres: small type must not shuffle the text. */
        fun contentRows(glyphs: List<PDFGlyph>): List<List<PDFGlyph>> {
            if (glyphs.none { it.sourceLine != null || it.sourceOrder != null }) return rows(glyphs)
            val known = glyphs.all { (it.sourceLine ?: -1) >= 0 && (it.sourceOrder ?: -1) >= 0 }
            if (!known || glyphs.distinctBy { it.sourceOrder }.size != glyphs.size) {
                throw PDFParseError(Code.ambiguous, stage = Stage.textOrder, branch = Branch.b357)
            }
            // The room can be drawn before the subject. Place whole lines vertically,
            // but never merge them or sort characters within a line.
            fun center(row: List<PDFGlyph>) = row.map { it.cy }.sorted()[row.size / 2]
            return glyphs.groupBy { it.sourceLine }.values
                .map { row -> row.sortedBy { it.sourceOrder } }
                .sortedWith(compareBy({ center(it) }, { it.first().sourceOrder }))
        }
    }
}

fun List<PDFGlyph>.text(): String = joinToString("") { it.text }

fun List<PDFGlyph>.bounds(): PDFBox =
    PDFBox(minOf { it.x }, minOf { it.y }, maxOf { it.x + it.width }, maxOf { it.y + it.height })
