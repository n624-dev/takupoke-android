package jp.n624.takupoke.core.pdf

import jp.n624.takupoke.core.pdf.PDFParseError.Branch
import jp.n624.takupoke.core.pdf.PDFParseError.Code
import jp.n624.takupoke.core.pdf.PDFParseError.Stage
import jp.n624.takupoke.core.special.PDF239SpecialScheduleParser
import jp.n624.takupoke.core.special.periodAnnotationPattern
import kotlin.math.abs

/** Both readers supply their own class labels and printed text before membership is decided. */
internal object PDF239WeeklyGeometry {
    private const val maximumRecords = PDF239SchoolParser.maximumRecords

    class Content<T>(val text: String, val value: T)

    fun <T> read(
        grid: PDF239Grid, header: List<PDFGlyph>, check: () -> Unit,
        label: (PDFBox, List<PDFGlyph>, Double) -> String,
        readCell: (PDFBox, String, Int, Int) -> Content<T>?,
    ): Pair<List<Claim<T>>, List<PDFTimetableSlot>?> {
        val page = grid.page
        val first = grid.box(header[0].cx, header[0].cy)
        val rightEdge = try {
            grid.box(header.last().cx, header.last().cy).right
        } catch (error: PDFParseError) {
            if (error.code != Code.unsupported) throw error
            null
        }
        val classBox = grid.box(first.left - 2, first.bottom + 20)
        // A lower table can reuse the right border without a grade and class column beside it.
        val verticals = page.lines.filter {
            grid.inspect()
            it.vertical
        }
        val bodyBottom = minOf(
            verticals.filter { abs(it.x1 - classBox.right) < 0.3 }.maxOfOrNull { it.y2 }
                ?: throw PDFParseError(Code.unsupported, page = 1, stage = Stage.gridColumn, branch = Branch.b379),
            verticals.filter { classBox.left - 2 < it.x1 && it.x1 < classBox.right }.maxOf { it.y2 },
            verticals.filter { it.x1 < classBox.left - 2 }.maxOfOrNull { it.y2 } ?: page.height,
        )
        val classRows = PDF239Grid.rows(
            page.glyphs.filter { classBox.left < it.cx && it.cx < classBox.right && it.cy > first.bottom && it.cy < bodyBottom },
        )
        val output = mutableListOf<Claim<T>>()
        val provenSlots = mutableListOf<PDFTimetableSlot>()
        var fullScopeProven = true
        for ((classIndex, glyphs) in classRows.withIndex()) {
            check()
            val y = glyphs.sumOf { it.cy } / glyphs.size
            val name = label(classBox, glyphs, y)
            val classCell = grid.box((classBox.left + classBox.right) / 2, y)
            val band = if (classIndex == 0 && rightEdge != null) {
                val belowPeriods = if (classCell.top < header[0].cy) classCell.copy(top = first.bottom) else classCell
                headingBand(grid, belowPeriods, header, rightEdge, glyphs.minOf { it.y }, first.bottom)
                    ?: Band(belowPeriods, null, false)
            } else Band(classCell, null, false)
            val row = band.row
            val last = classIndex == classRows.lastIndex
            // A divider within the label columns can coincide with a lesson subdivision.
            // Only their terminal rule closes the table, even if the footer reuses its sides.
            val closed = last && row.bottom >= bodyBottom - halfStroke &&
                grid.dividerRun(row.bottom, (row.left + row.right) / 2)?.let {
                    it.start <= row.left + 0.8 && it.endInclusive >= (rightEdge ?: header.last().cx) - 0.8
                } == true
            val regions = mutableSetOf<PDFBox>()
            val periods = header.mapIndexed { column, heading ->
                check()
                val top = band.tops?.get(column)
                val local = row.copy(top = top ?: row.top)
                val boxes = if (last) lastCells(grid, local, heading.cx, header, closed, check)
                    else cells(grid, local, heading.cx)
                // A clipped heading rule can leave the annotations inside the first physical box.
                if (top == null) boxes else boxes.map { it.copy(top = maxOf(top, it.top)) }
            }
            // A blank strip shared by the whole table is outside the period rows. A blank
            // subdivision in just one column still contributes to its class height.
            val closing = periods.first().lastOrNull()?.bottom
            val blankBand = last && closing != null && periods.all {
                it.size > 1 && abs(it.last().bottom - closing) <= halfStroke && grid.glyphs(it.last()).isEmpty()
            }
            for ((column, physical) in periods.withIndex()) {
                check()
                val boxes = if (blankBand) physical.dropLast(1) else physical
                regions += boxes
                // Measure the share against this period's connected cells. Coverage
                // still uses the label, so an uneven end cannot prove a blank.
                // An empty box below the label is no part of the class height.
                val occupied = boxes.lastOrNull { grid.glyphs(it).isNotEmpty() }?.bottom ?: row.bottom
                val periodRow = if (last && boxes.isNotEmpty()) {
                    row.copy(bottom = minOf(boxes.last().bottom, maxOf(row.bottom, occupied)))
                } else row
                for (box in boxes) {
                    val content = readCell(box, name, classIndex, column) ?: continue
                    output += Claim(lessonBounds(grid, box), box, header[column].cx, periodRow, boxes, classIndex, column, content)
                }
            }
            fullScopeProven = fullScopeProven && !band.inferred && rightEdge != null && provenSlots.size <= maximumRecords - header.size &&
                PDF239SchoolParser.coversFullRow(row, classBox.right, rightEdge, regions)
            provenSlots += header.indices.map { PDFTimetableSlot(name, it / 8 + 1, it % 8 + 1) }
        }
        if (output.isEmpty()) throw PDFParseError(Code.unsupported, page = 1, branch = Branch.b370)
        // Only claims with the same outside borders, divider and printed content can
        // describe the same lesson. A vertical separator makes two independent groups.
        val claims = output.groupBy { it.physicalKey }
        val rejected = mutableSetOf<Claim<T>>()
        for (group in claims.values) {
            check()
            for (members in group.groupBy { it.row.top }.values) {
                if (members.all { it.isSpillover(group, grid, header) }) rejected += members
            }
        }
        return output.filterNot { it in rejected } to provenSlots.takeIf { fullScopeProven }
    }

    private const val epsilon = 1e-7
    private const val displacement = 1.5

    // No lesson fits between two strokes this close, so they are one heading rule.
    private const val headingDisplacement = 3.0
    private const val lessonHeight = 15.0

    /** Follow adjacent pieces of the same divider, including pieces between period centres. */
    private fun lessonBounds(grid: PDF239Grid, box: PDFBox): PDFBox {
        fun boundary(y: Double, upper: Boolean): Double {
            val parts = grid.rules(y - displacement, y + displacement).filter {
                grid.inspect()
                it.x1 < box.right - 0.8 && it.x2 > box.left + 0.8
            }
            if (parts.size < 2) return y
            // Walk along the divider, including steps that lie entirely between
            // the period centres. Parallel strokes are not adjoining fragments.
            var end = Double.NEGATIVE_INFINITY
            var extent = y
            var includesBoundary = false
            for (part in parts.sortedWith { a, b ->
                grid.inspect()
                a.x1.compareTo(b.x1)
            }) {
                grid.inspect()
                if (abs(part.x1 - end) > 0.8) {
                    if (includesBoundary) return extent
                    extent = y
                }
                includesBoundary = includesBoundary || part.y1 == y
                extent = if (upper) minOf(extent, part.y1) else maxOf(extent, part.y1)
                end = part.x2
            }
            return if (includesBoundary) extent else y
        }
        return box.copy(top = boundary(box.top, true), bottom = boundary(box.bottom, false))
    }

    class Claim<T>(
        val bounds: PDFBox, val box: PDFBox, private val x: Double,
        val row: PDFBox, boxes: List<PDFBox>, val classIndex: Int, val column: Int, val content: Content<T>,
    ) {
        val physicalKey = bounds to content.text
        private val height = row.bottom - row.top
        private val overlap = minOf(row.bottom, bounds.bottom) - maxOf(row.top, bounds.top)
        private val coversHalf = overlap * 2 + epsilon >= minOf(height, bounds.bottom - bounds.top)
        private val isPart = boxes.size > 2 && boxes.any {
            it != box && it.top >= row.top - 1 && it.bottom <= row.bottom + 1 &&
                overlap * 4 + epsilon >= (it.bottom - it.top) * 3
        }

        fun isSpillover(claims: List<Claim<T>>, grid: PDF239Grid, header: List<PDFGlyph>): Boolean {
            // Equal parts of a divided row are drawn on purpose, also beside other joint lessons.
            if (coversHalf || isPart) return false
            val neighbour = claims.firstOrNull {
                it.coversHalf && (abs(row.bottom - it.row.top) < epsilon || abs(row.top - it.row.bottom) < epsilon)
            } ?: return false
            val fromAbove = neighbour.row.top < row.top
            val boundary = if (fromAbove) row.top else row.bottom
            val divider = if (fromAbove) box.bottom else box.top
            // A divider beside a period that also draws the class boundary splits
            // that class. Without the boundary, separate cells sharing one line
            // instead show that the class line itself has moved.
            val run = grid.dividerRun(divider, x)
            if (run != null) {
                var displaced = false
                for (heading in header) {
                    if (heading.cx in box.left..box.right || heading.cx !in run) continue
                    if (grid.hasRule(heading.cx, boundary)) return false
                    displaced = true
                }
                // A strip of a third of the row that has room for a lesson is one of its parts, not a line drawn askew.
                if (displaced && (overlap * 3 + epsilon < height || overlap < lessonHeight)) return true
            }
            return (overlap + 0.3) * 10 + epsilon < height * 3
        }
    }

    private class Band(val row: PDFBox, val tops: List<Double>?, val inferred: Boolean)

    /** Use the first boundary under the annotations in each column. Later lesson
     * dividers must never fill a missing section of the heading rule. */
    private fun headingBand(
        grid: PDF239Grid, row: PDFBox, header: List<PDFGlyph>, right: Double, labelTop: Double, headingBottom: Double,
    ): Band? {
        val rules = grid.rules(row.top + 0.3, labelTop).filter {
            grid.inspect()
            it.x2 > row.right && it.x1 < right
        }
        val first = rules.firstOrNull()?.y1 ?: return null
        val glyphs = grid.glyphs(PDFBox(row.right, row.top, right, first))
        if (glyphs.isEmpty()) {
            var reached = row.right
            for (rule in rules.filter { it.y1 <= first + 0.5 }.sortedBy { it.x1 }) {
                if (rule.x1 <= reached + 3) reached = maxOf(reached, rule.x2)
            }
            if (reached < right - 3) return null
            val divided = grid.page.lines.any {
                grid.inspect()
                it.vertical && row.right + 0.8 < it.x1 && it.x1 < right - 0.8 && it.y1 < first - 0.8 && it.y2 > row.top + 0.8
            }
            if (divided) return null
            return Band(row.copy(top = first), null, false)
        }
        val labels = PDF239SpecialScheduleParser.runs(glyphs)
        val captions = labels.filterNot { periodAnnotationPattern.matches(it.text) }
        if (captions.any { !it.text.endsWith("時限") } || captions.isNotEmpty() && row.top > headingBottom + 3) return null
        val days = labels.map { label -> header.indices.minBy { abs(header[it].cx - label.cx) } / 8 }
        val local = header.map { heading ->
            rules.firstOrNull {
                grid.inspect()
                it.y1 <= first + headingDisplacement && heading.cx in it.x1..it.x2
            }?.y1
        }
        if (local.indices.filter { local[it] != null }.map { it / 8 }.distinct().size < 2) return null
        // A single period caption needs a shared rule close to the period numbers.
        // A short divider or an isolated lesson in the upper part is insufficient.
        if (days.distinct().size < 2) {
            val count = local.count { it != null }
            val shared = local.first() != null && count * 2 >= header.size || count * 4 >= header.size * 3
            if (captions.isEmpty() || !shared || first > (row.top + labelTop) / 2) return null
        }
        val last = local.filterNotNull().maxOrNull() ?: return null
        // Text between displaced strokes can be the first lesson. Never move
        // its top below that text just to match a neighbouring segment.
        if (grid.glyphs(PDFBox(row.right, first, right, last)).isNotEmpty()) return null
        return Band(row.copy(top = first), local.map { it ?: first }, inferred = null in local)
    }

    private fun cuts(grid: PDF239Grid, x: Double, top: Double, bottom: Double) = sequence {
        var previous = top + 1
        for (rule in grid.rules(top, bottom)) {
            grid.inspect()
            if (rule.y1 > previous && rule.x1 - 0.5 <= x && x <= rule.x2 + 0.5) {
                previous = rule.y1
                yield(previous)
            }
        }
    }

    private fun cells(grid: PDF239Grid, row: PDFBox, x: Double): List<PDFBox> {
        val edges = cuts(grid, x, row.top, row.bottom).filter { it < row.bottom - 1 }
        return (sequenceOf(row.top) + edges + sequenceOf(row.bottom)).zipWithNext()
            .filter { (top, bottom) -> bottom - top + epsilon >= 2 }
            .map { (top, bottom) -> grid.box(x, (top + bottom) / 2) }.distinct().toList()
    }

    // Thin painted rectangles are represented by their centre lines (up to 2.1 pt wide).
    private const val halfStroke = 1.05

    private fun continuesBeside(grid: PDF239Grid, box: PDFBox, y: Double): Boolean =
        grid.rules(y - 0.8, y + 0.8).any {
            grid.inspect()
            box.left - 1 in it.x1..it.x2 || box.right + 1 in it.x1..it.x2
        }

    /** Walk from the class top. At a merge the outside edges of the *lower* region
     * continue from above, even though an interior period separator ends there. */
    private fun lastCells(
        grid: PDF239Grid, row: PDFBox, x: Double, header: List<PDFGlyph>, closed: Boolean, check: () -> Unit,
    ): List<PDFBox> {
        val result = mutableListOf<PDFBox>()
        var top = row.top
        for (bottom in cuts(grid, x, row.top, if (closed) row.bottom else grid.page.height)) {
            grid.inspect()
            if (bottom - top + epsilon < 2) {
                top = bottom
                continue
            }
            check()
            val inside = minOf(bottom, row.bottom) - top
            val y = if (inside >= 2) top + inside / 2 else (top + bottom) / 2
            val previous = result.lastOrNull()
            val box = if (previous == null) grid.box(x, y) else {
                val column = grid.columnOrNull(x, y) ?: break
                column.copy(top = top, bottom = bottom)
            }
            val sides = listOf(box.left, box.right)
            val spansTable = box.left < header.first().cx && box.right > header.last().cx
            if (spansTable && previous == null) {
                val closing = grid.brokenClosingRule(box, x, header, row.bottom)
                if (closing != null) return listOf(box.copy(bottom = closing))
            }
            if (previous != null) {
                if (spansTable) break
                // A split after a merged strip has a matching divider beside the
                // new cell. An isolated restart with its own top is a separate box.
                val beside = continuesBeside(grid, box, top)
                val connected = sides.all { edge ->
                    val above = grid.border(edge, top - halfStroke, top - halfStroke)
                    val end = minOf(bottom, row.bottom).coerceAtLeast(y)
                    val below = grid.connectedBorder(edge, top, end - halfStroke - epsilon)
                    below && (above || beside)
                }
                if (!connected || top > previous.bottom + epsilon && !beside) break
            }
            if (bottom > row.bottom + epsilon) {
                // A missing cut at the period centre cannot join a spanning footer
                // to a row whose neighbouring rules and period borders end together.
                val crossing = sides.all {
                    grid.border(it, row.bottom - halfStroke, row.bottom + halfStroke) &&
                        grid.connectedBorder(it, row.bottom, bottom - halfStroke - epsilon)
                }
                val shared = continuesBeside(grid, box, bottom)
                // An isolated subdivision below a short label needs both sides
                // continuing through its top, not a new box starting there.
                if (top >= row.bottom - epsilon) {
                    if (!crossing) break
                    if (!shared && !sides.all { grid.border(it, top - halfStroke, top + halfStroke) }) break
                }
                if (!crossing) {
                    // A later table can supply a shared horizontal rule across
                    // the notes, long after these period borders have stopped.
                    val detached = previous != null && sides.any {
                        !grid.connectedBorder(it, top, bottom - halfStroke - epsilon)
                    }
                    val ends = grid.rules(row.bottom - 0.8, row.bottom + 0.8)
                    val left = ends.any {
                        grid.inspect()
                        it.x1 < x && it.x2 >= box.left
                    }
                    val right = ends.any {
                        grid.inspect()
                        it.x2 > x && it.x1 <= box.right
                    }
                    if (detached || !shared || left && right) {
                        val clipped = box.copy(bottom = row.bottom)
                        if (row.bottom - top >= 2 && (!detached || grid.glyphs(clipped).isNotEmpty())) result += clipped
                        break
                    }
                }
            }
            result += box
            top = bottom
        }
        if (result.isEmpty()) return cells(grid, row, x)
        return result.distinct()
    }
}
