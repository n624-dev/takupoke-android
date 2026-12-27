package jp.n624.takupoke.core.pdf

import jp.n624.takupoke.core.pdf.PDFParseError.Branch
import jp.n624.takupoke.core.pdf.PDFParseError.Code
import jp.n624.takupoke.core.pdf.PDFParseError.Stage
import kotlin.math.abs

/** Indexed rules and glyphs for the printed table. */
class PDF239Grid(val page: PDFPageLayout, private val check: () -> Unit = {}) {
    private var work = 0

    internal fun inspect() {
        if (++work % 256 == 0) {
            check()
            if (work > 32_000_000) throw PDFParseError(Code.limit, branch = Branch.b368)
        }
    }

    private inline fun <T> List<T>.lowerBound(value: Double, coordinate: (T) -> Double): Int {
        var low = 0
        var high = size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (coordinate(get(mid)) < value) low = mid + 1 else high = mid
        }
        return low
    }

    // For each x, store the furthest endpoint of any stroke starting at or
    // before a given y. Even thousands of fragments on one edge need one lookup.
    private inner class Border(lines: List<PDFRule>) {
        private val starts = lines.sortedWith { a, b ->
            inspect()
            a.y1.compareTo(b.y1)
        }
        private val ends = DoubleArray(starts.size)

        init {
            var end = Double.NEGATIVE_INFINITY
            for ((index, line) in starts.withIndex()) {
                inspect()
                end = maxOf(end, line.y2)
                ends[index] = end
            }
        }

        fun reach(top: Double): Double {
            inspect()
            val count = starts.lowerBound(Math.nextUp(top), PDFRule::y1)
            return if (count == 0) Double.NEGATIVE_INFINITY else ends[count - 1]
        }
    }

    private val vertical by lazy {
        val lines = sortedMapOf<Double, MutableList<PDFRule>>()
        for (line in page.lines) {
            inspect()
            if (line.vertical) lines.getOrPut(line.x1) { mutableListOf() }.add(line)
        }
        lines.map { (x, strokes) -> x to Border(strokes) }
    }
    private val horizontal by lazy {
        val lines = mutableSetOf<PDFRule>()
        for (line in page.lines) {
            inspect()
            if (line.horizontal) lines += line
        }
        lines.sortedWith { a, b ->
            inspect()
            a.y1.compareTo(b.y1)
        }
    }
    private val byHeight by lazy {
        page.glyphs.sortedWith { a, b ->
            inspect()
            a.cy.compareTo(b.cy)
        }
    }

    internal fun rules(top: Double, bottom: Double): List<PDFRule> {
        val start = horizontal.lowerBound(top, PDFRule::y1)
        val end = horizontal.lowerBound(Math.nextUp(bottom), PDFRule::y1)
        return horizontal.subList(start, end)
    }

    internal fun hasRule(x: Double, y: Double) = rules(y, y).any {
        inspect()
        x in it.x1..it.x2
    }

    /** Join touching pieces of a horizontal line, stopping at a gap between cells. */
    internal fun dividerRun(y: Double, x: Double): ClosedFloatingPointRange<Double>? {
        val parts = rules(y, y).sortedWith { a, b ->
            inspect()
            a.x1.compareTo(b.x1)
        }
        var left = Double.POSITIVE_INFINITY
        var right = Double.NEGATIVE_INFINITY
        for (part in parts) {
            inspect()
            if (part.x1 > right + 0.8) {
                if (x in left..right) break
                left = part.x1
            }
            right = maxOf(right, part.x2)
        }
        return (left..right).takeIf { x in it }
    }

    /** Follow the two rules on either side of a hole through a spanning
     * lesson's closing border and the top of the next box. A single rule closes it
     * only with a short hole beside the lower border of the class cell. */
    internal fun brokenClosingRule(box: PDFBox, x: Double, header: List<PDFGlyph>, classBottom: Double): Double? {
        if (box.bottom - box.top < 2) return null
        val before = header.lastOrNull { it.cx < x }?.cx ?: box.left
        val after = header.firstOrNull { it.cx > x }?.cx ?: box.right
        val broken = rules(box.top + 1, box.bottom - 0.3).asSequence().map {
            inspect()
            it.y1
        }.distinct().filter { y ->
            val left = dividerRun(y, before)
            val right = dividerRun(y, after)
            left != null && right != null && left.start <= box.left + 0.8 && right.endInclusive >= box.right - 0.8 &&
                left.endInclusive < x && right.start > x
        }.take(2).toList()
        if (broken.size == 1) {
            return broken[0].takeIf { y ->
                abs(y - classBottom) <= 5 && dividerRun(y, before)!!.endInclusive >= x - 3 && dividerRun(y, after)!!.start <= x + 3
            }
        }
        if (broken.size != 2) return null
        val (end, restart) = broken
        val closed = listOf(box.left, box.right).all { border(it, restart + 0.8, box.bottom - 0.8) }
        return end.takeIf { closed && glyphs(box.copy(top = end, bottom = restart)).isEmpty() }
    }

    private fun reach(x: Double, top: Double): Double {
        var end = Double.NEGATIVE_INFINITY
        var index = vertical.lowerBound(x - 0.8) { it.first }
        while (index < vertical.size && vertical[index].first <= x + 0.8) {
            end = maxOf(end, vertical[index++].second.reach(top))
        }
        return end
    }

    internal fun border(x: Double, top: Double, bottom: Double) = reach(x, top) >= bottom

    /** Follow independently painted fragments without moving away from the original edge. */
    internal fun connectedBorder(x: Double, top: Double, bottom: Double): Boolean {
        var end = top
        while (end < bottom) {
            val next = reach(x, end + 3)
            if (next <= end) return false
            end = next
        }
        return true
    }

    private fun edge(x: Double, y: Double, left: Boolean): Double? {
        var index = if (left) vertical.lowerBound(x - 0.5) { it.first } - 1
            else vertical.lowerBound(Math.nextUp(x + 0.5)) { it.first }
        while (index in vertical.indices) {
            val (position, border) = vertical[index]
            if (border.reach(y + 0.8) >= y - 0.8) return position
            index += if (left) -1 else 1
        }
        return null
    }

    private fun divider(x: Double, y: Double, above: Boolean): Double? {
        var index = if (above) horizontal.lowerBound(y - 0.5, PDFRule::y1) - 1
            else horizontal.lowerBound(Math.nextUp(y + 0.5), PDFRule::y1)
        while (index in horizontal.indices) {
            inspect()
            val rule = horizontal[index]
            if (rule.x1 - 0.8 <= x && x <= rule.x2 + 0.8) return rule.y1
            index += if (above) -1 else 1
        }
        return null
    }

    internal fun columnOrNull(x: Double, y: Double): PDFBox? {
        val left = edge(x, y, true) ?: return null
        val right = edge(x, y, false) ?: return null
        return PDFBox(left, 0.0, right, page.height)
    }

    fun column(x: Double, y: Double): PDFBox = columnOrNull(x, y)
        ?: throw PDFParseError(Code.unsupported, stage = Stage.gridColumn, branch = Branch.b360)

    fun box(x: Double, y: Double): PDFBox {
        val columns = columnOrNull(x, y)
        val top = divider(x, y, true)
        val bottom = divider(x, y, false)
        if (columns == null || top == null || bottom == null) {
            throw PDFParseError(Code.unsupported, stage = Stage.gridCell, branch = Branch.b358)
        }
        return columns.copy(top = top, bottom = bottom)
    }

    /** The glyphs whose centre lies strictly between two heights. */
    internal fun glyphs(top: Double, bottom: Double): List<PDFGlyph> {
        val start = byHeight.lowerBound(Math.nextUp(top), PDFGlyph::cy)
        val end = byHeight.lowerBound(bottom, PDFGlyph::cy)
        return if (start < end) byHeight.subList(start, end) else emptyList()
    }

    fun glyphs(box: PDFBox): List<PDFGlyph> {
        val start = byHeight.lowerBound(box.top + 0.3, PDFGlyph::cy)
        val end = byHeight.lowerBound(box.bottom - 0.3, PDFGlyph::cy)
        if (start >= end) return emptyList()
        return byHeight.subList(start, end).filter {
            inspect()
            box.left + 0.3 < it.cx && it.cx < box.right - 0.3 && box.top + 0.3 < it.cy
        }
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
