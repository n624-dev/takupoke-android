package jp.n624.takupoke.core.recovery

import jp.n624.takupoke.core.pdf.PDFBox
import jp.n624.takupoke.core.pdf.PDFGlyph
import jp.n624.takupoke.core.pdf.PDFPageLayout
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.pdf.PDFParseError.Code
import jp.n624.takupoke.core.pdf.PDFParseError.Stage
import jp.n624.takupoke.core.special.SpecialDividers
import kotlin.math.abs

/** The ruled table of one page: PDFGrid of iOS, which only the recovery uses there too. Normal parsing never reads through it. */
internal class RecoveryGrid(
    private val page: PDFPageLayout,
    private val check: () -> Unit,
    specialPage: Int? = null,
    isReturn: Boolean = false,
) {
    private val dividers = specialPage?.let { SpecialDividers(page, it, isReturn) }
    private var visits = 0
    private val byHeight: List<Int> by lazy {
        page.glyphs.indices.sortedWith { a, b ->
            visit()
            page.glyphs[a].cy.compareTo(page.glyphs[b].cy)
        }
    }
    private val baselines = HashMap<PDFBox, List<Double>?>()

    private fun visit(amount: Int = 1) {
        val old = visits
        visits += amount
        if (visits > 64_000_000) throw PDFParseError(Code.limit, stage = Stage.gridCell)
        if (old / 128 != visits / 128) check()
    }

    fun box(x: Double, y: Double): PDFBox {
        check()
        visit(page.lines.size * 2)
        var left = Double.NEGATIVE_INFINITY
        var top = Double.NEGATIVE_INFINITY
        var right = Double.POSITIVE_INFINITY
        var bottom = Double.POSITIVE_INFINITY
        for (line in page.lines) {
            if (line.vertical && line.y1 - 0.8 <= y && y <= line.y2 + 0.8) {
                if (line.x1 < x - 0.5) left = maxOf(left, line.x1)
                if (line.x1 > x + 0.5) right = minOf(right, line.x1)
            }
            if (line.horizontal && line.x1 - 0.8 <= x && x <= line.x2 + 0.8) {
                if (line.y1 < y - 0.5) top = maxOf(top, line.y1)
                if (line.y1 > y + 0.5) bottom = minOf(bottom, line.y1)
            }
        }
        if (!left.isFinite() || !top.isFinite() || !right.isFinite() || !bottom.isFinite()) throw unsupported(Stage.gridCell)
        return PDFBox(left, top, right, bottom)
    }

    /** The glyphs whose centre lies inside the cell, in the order of the file. */
    fun glyphs(box: PDFBox): List<PDFGlyph> {
        check()
        var low = 0
        var high = byHeight.size
        while (low < high) {
            visit()
            val middle = low + (high - low) / 2
            if (page.glyphs[byHeight[middle]].cy <= box.top + 0.3) low = middle + 1 else high = middle
        }
        val selected = mutableListOf<Int>()
        for (offset in low until byHeight.size) {
            val glyph = page.glyphs[byHeight[offset]]
            if (glyph.cy >= box.bottom - 0.3) break
            visit()
            if (box.left + 0.3 < glyph.cx && glyph.cx < box.right - 0.3) selected += byHeight[offset]
        }
        return selected.sorted().map { page.glyphs[it] }
    }

    fun timetableText(glyphs: List<PDFGlyph>): List<String> {
        check()
        if (glyphs.sumOf { RecoveryText.bytes(it.text) } > 4096) throw overLimit()
        val rows = contentRows(glyphs)
        if (glyphs.none { it.sourceLine != null }) return rows.map(RecoveryText::joined)
        // Only fragments of one printed line are joined; differing font bounds cannot change the order of the lines.
        val bands = mutableListOf<MutableList<Fragment>>()
        for (fragment in rows.map(::Fragment)) {
            val aligned = bands.filter { band ->
                band.all { abs(it.top - fragment.top) <= 0.35 && abs(it.bottom - fragment.bottom) <= 0.35 }
            }
            if (aligned.size > 1) throw ambiguous(Stage.fragmentAlignment)
            val band = aligned.firstOrNull()
            if (band == null) {
                bands += mutableListOf(fragment)
                continue
            }
            if (!band.all { if (it.left < fragment.left) it.precedes(fragment) else fragment.precedes(it) }) {
                throw ambiguous(Stage.fragmentOverlap)
            }
            band += fragment
        }
        return bands.map { band -> band.sortedBy { it.left }.joinToString("") { RecoveryText.joined(it.glyphs) } }
    }

    private class Fragment(val glyphs: List<PDFGlyph>) {
        val left = glyphs.minOf { it.x }
        val right = glyphs.maxOf { it.x + it.width }
        val top = glyphs.minOf { it.y }
        val bottom = glyphs.maxOf { it.y + it.height }

        /** A small overhang is allowed only when the text order and the glyph edges both advance to the right. */
        fun precedes(next: Fragment): Boolean {
            if (right <= next.left + 0.1) return true
            val end = glyphs.last()
            val start = next.glyphs.first()
            return left < next.left && right < next.right && end.sourceOrder!! < start.sourceOrder!! &&
                end.x < start.x && end.x + end.width < start.x + start.width
        }
    }

    fun lessonBox(x: Double, y: Double): PDFBox {
        val cell = box(x, y)
        if (dividers == null) return cell
        visit(page.lines.size)
        return dividers.cell(x, cell)
    }

    fun contentBox(x: Double, y: Double, contentTop: Double?): PDFBox {
        val part = lessonBox(x, y)
        return if (contentTop != null && part.top < contentTop) part.copy(top = contentTop) else part
    }

    /** Every lesson cell inside the identified class rows and period columns; notes elsewhere cannot set the field positions. */
    fun lessonBoxes(rows: List<PDFBox>, columns: List<Double>, contentTop: Double?): List<PDFBox> {
        val boxes = LinkedHashSet<PDFBox>()
        for (row in rows) {
            for (x in columns) {
                visit(page.lines.size + 1)
                val cuts = page.lines.filter {
                    it.horizontal && it.x1 - 0.5 <= x && x <= it.x2 + 0.5 && row.top + 1 < it.y1 && it.y1 < row.bottom - 1
                }.map { it.y1 }.distinct().sorted()
                for ((top, bottom) in (listOf(row.top) + cuts + row.bottom).zipWithNext()) {
                    if (bottom - top < 2) continue
                    val cell = contentBox(x, (top + bottom) / 2, contentTop)
                    if (cell.top < row.top - 0.8 || cell.bottom > row.bottom + 0.8) throw ambiguous(Stage.gridCell)
                    boxes += cell
                    if (boxes.size > 10_000) throw overLimit()
                }
            }
        }
        return boxes.toList()
    }

    /**
     * Subject, teacher and room of a cell. A missing row must not move the next one into its place: with fewer than
     * three rows, only complete cells of the same height decide which role each printed position has.
     */
    fun lessonFields(box: PDFBox, lines: List<String>, referenceBoxes: List<PDFBox>): List<String> {
        check()
        if (lines.size == 3) return lines
        if (lines.isEmpty() || lines.size > 3) throw ambiguous(Stage.lessonLines)
        val height = box.bottom - box.top
        val seen = HashSet<PDFBox>()
        val references = referenceBoxes.mapNotNull { other ->
            visit()
            if (!seen.add(other)) return@mapNotNull null
            if (seen.size > 10_000) throw PDFParseError(Code.limit, stage = Stage.gridCell)
            if (abs(other.bottom - other.top - height) < 0.5) baselines(other) else null
        }
        val rows = rows(glyphs(box))
        if (rows.size != lines.size) throw ambiguous(Stage.lessonLines)
        val candidates = references.mapNotNull { fields(it, rows, lines, box) }.toSet()
        // Two references that disagree are conflicting evidence, not a choice.
        return candidates.singleOrNull()?.takeIf { it[0].isNotEmpty() } ?: throw ambiguous(Stage.lessonLines)
    }

    private fun fields(reference: List<Double>, rows: List<List<PDFGlyph>>, lines: List<String>, box: PDFBox): List<String>? {
        visit()
        val gaps = reference.zipWithNext { a, b -> b - a }
        if (gaps.any { it <= 2 }) return null
        val tolerance = minOf(0.75, gaps.min() / 3)
        val fields = mutableListOf("", "", "")
        val assigned = mutableSetOf<Int>()
        for ((row, text) in rows.zip(lines)) {
            val center = center(row, box)
            val role = reference.indices.singleOrNull { abs(reference[it] - center) <= tolerance }
            if (role == null || !assigned.add(role)) return null
            fields[role] = text
        }
        return fields
    }

    private fun baselines(box: PDFBox): List<Double>? {
        if (box in baselines) return baselines[box]
        val glyphs = glyphs(box)
        val text = try {
            timetableText(glyphs)
        } catch (error: PDFParseError) {
            if (error.code != Code.ambiguous && error.code != Code.unsupported) throw error
            emptyList()
        }
        val rows = rows(glyphs)
        val complete = text.size == 3 && rows.size == 3 && text.none(RecoveryRole::hasLabelPrefix)
        return (if (complete) rows.map { center(it, box) } else null).also { baselines[box] = it }
    }

    private fun center(row: List<PDFGlyph>, box: PDFBox) = row.sumOf { it.cy } / row.size - box.top

    companion object {
        fun rows(glyphs: List<PDFGlyph>): List<List<PDFGlyph>> {
            val rows = mutableListOf<MutableList<PDFGlyph>>()
            for (glyph in glyphs.sortedBy { it.cy }) {
                val last = rows.lastOrNull()
                if (last != null && abs(last.first().cy - glyph.cy) <= 2) last.add(glyph) else rows.add(mutableListOf(glyph))
            }
            return rows.map { row -> row.sortedBy { it.cx } }
        }

        /** Cell content follows the text order of the PDF, not the glyph centres. */
        fun contentRows(glyphs: List<PDFGlyph>): List<List<PDFGlyph>> {
            if (glyphs.none { it.sourceLine != null || it.sourceOrder != null }) return rows(glyphs)
            val ordered = glyphs.all { (it.sourceLine ?: -1) >= 0 && (it.sourceOrder ?: -1) >= 0 }
            if (!ordered || glyphs.distinctBy { it.sourceOrder }.size != glyphs.size) throw ambiguous(Stage.textOrder)
            return glyphs.groupBy { it.sourceLine }.values.map { row -> row.sortedBy { it.sourceOrder } }
                .sortedWith(compareBy({ row -> row.map { it.cy }.sorted()[row.size / 2] }, { row -> row.first().sourceOrder }))
        }
    }
}
