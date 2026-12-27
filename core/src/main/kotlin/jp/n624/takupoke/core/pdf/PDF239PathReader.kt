package jp.n624.takupoke.core.pdf

import jp.n624.takupoke.core.pdf.PDFParseError.Branch
import jp.n624.takupoke.core.pdf.PDFParseError.Code
import jp.n624.takupoke.core.pdf.PDFParseError.Stage
import kotlin.math.abs

data class PDFPoint(val x: Double, val y: Double)

/** From the PDF's page space to displayed coordinates: top-left origin, after rotation. */
class PDF239DisplayTransform(
    private val left: Double,
    private val bottom: Double,
    private val pageWidth: Double,
    private val pageHeight: Double,
    private val rotation: Int,
) {
    private val turned = rotation == 90 || rotation == 270
    val width: Double = if (turned) pageHeight else pageWidth
    val height: Double = if (turned) pageWidth else pageHeight

    fun point(sourceX: Double, sourceY: Double): PDFPoint {
        val x = sourceX - left
        val y = sourceY - bottom
        return when (rotation) {
            90 -> PDFPoint(y, x)
            180 -> PDFPoint(pageWidth - x, y)
            270 -> PDFPoint(pageHeight - y, pageWidth - x)
            else -> PDFPoint(x, pageHeight - y)
        }
    }

    fun box(box: PDFBox): PDFBox {
        val a = point(box.left, box.top)
        val b = point(box.right, box.bottom)
        return PDFBox(minOf(a.x, b.x), minOf(a.y, b.y), maxOf(a.x, b.x), maxOf(a.y, b.y))
    }

    fun glyph(glyph: PDFGlyph): PDFGlyph {
        val box = box(PDFBox(glyph.x, glyph.y, glyph.x + glyph.width, glyph.y + glyph.height))
        return glyph.copy(x = box.left, y = box.top, width = box.right - box.left, height = box.bottom - box.top)
    }
}

/** Collects the painted rules of a page, drawn either as strokes or as thin filled rectangles. */
class PDF239PathReader(
    private val transform: PDF239DisplayTransform,
    private val check: () -> Unit = {},
    /** Also reads a divider that is drawn as a row of small filled squares. */
    private val dottedRules: Boolean = false,
) {
    private var ctm = PDF239TextMatrix()
    private val stack = ArrayDeque<PDF239TextMatrix>()
    private val paths = mutableListOf<MutableList<PDFPoint>>()
    private val rules = mutableListOf<PDFRule>()
    private val foundArrows = mutableListOf<PDFArrow>()
    private var operations = 0
    private var paintWork = 0
    val lines: List<PDFRule> get() = rules
    val arrows: List<PDFArrow> get() = foundArrows

    /** The path under construction, in displayed coordinates. */
    val currentPath: List<List<PDFPoint>> get() = paths

    fun operation(name: String, numbers: List<Double> = emptyList(), clip: PDFBox? = null, strokeRadius: Double = 0.0) {
        operations += 1
        if (operations > 1_000_000) throw PDFParseError(Code.limit, branch = Branch.b353)
        if (operations % 128 == 0) check()
        if (operandCounts[name] != numbers.size || !numbers.all { it.isFinite() }) {
            throw PDFParseError(Code.unreadable, branch = Branch.b352)
        }
        when (name) {
            "q" -> {
                if (stack.size >= 64) throw PDFParseError(Code.limit, branch = Branch.b348)
                stack.addLast(ctm)
            }
            "Q" -> ctm = stack.removeLastOrNull() ?: throw PDFParseError(Code.unreadable, branch = Branch.b347)
            "cm" -> ctm = PDF239TextMatrix.of(numbers).followedBy(ctm)
            "m" -> begin(Branch.b346, position(numbers[0], numbers[1]))
            "l" -> extend(position(numbers[0], numbers[1]))
            "re" -> {
                val (x, y, width, height) = numbers
                val start = position(x, y)
                begin(Branch.b344, start, position(x + width, y), position(x + width, y + height), position(x, y + height), start)
            }
            // A curve cannot form a table rule. Drop that subpath instead of joining across the curve.
            "c", "v", "y" -> paths.lastOrNull()?.clear()
            "h" -> close()
            "n" -> paths.clear()
            "S" -> paint(fill = false, stroke = true, clip, strokeRadius)
            "s" -> {
                close()
                paint(fill = false, stroke = true, clip, strokeRadius)
            }
            "f", "F", "f*" -> paint(fill = true, stroke = false, clip, strokeRadius)
            "B", "B*" -> paint(fill = true, stroke = true, clip, strokeRadius)
            "b", "b*" -> {
                close()
                paint(fill = true, stroke = true, clip, strokeRadius)
            }
        }
    }

    private fun position(x: Double, y: Double) = transform.point(ctm.x(x, y), ctm.y(x, y))

    private fun begin(limit: Branch, vararg points: PDFPoint) {
        paths.add(points.toMutableList())
        if (paths.size > 10_000) throw PDFParseError(Code.limit, branch = limit)
    }

    private fun extend(point: PDFPoint) {
        val path = paths.lastOrNull() ?: return
        path += point
        if (path.size > 10_000) throw PDFParseError(Code.limit, branch = Branch.b345)
    }

    private fun close() {
        val path = paths.lastOrNull()
        if (!path.isNullOrEmpty() && path.last() != path.first()) path += path.first()
    }

    /** Operator limits do not cover the work within one paint; count points, paths and comparisons over the page. */
    private fun consumePaintWork() {
        paintWork += 1
        if (paintWork > 1_000_000) throw PDFParseError(Code.limit, branch = Branch.b350)
        if (paintWork % 128 == 0) check()
    }

    private fun line(a: PDFPoint, b: PDFPoint, clip: PDFBox?, radius: Double) {
        val vertical = when {
            abs(a.x - b.x) < 0.2 && abs(a.y - b.y) > 0.1 -> true
            abs(a.y - b.y) < 0.2 && abs(a.x - b.x) > 0.1 -> false
            else -> return
        }
        val p = if (vertical) a.x else a.y
        val q = if (vertical) b.x else b.y
        val centre = (p + q) / 2
        var start = if (vertical) minOf(a.y, b.y) else minOf(a.x, b.x)
        var end = if (vertical) maxOf(a.y, b.y) else maxOf(a.x, b.x)
        if (clip != null) {
            start = maxOf(start, if (vertical) clip.top else clip.left)
            end = minOf(end, if (vertical) clip.bottom else clip.right)
            if (end - start <= 0.1) return
            val low = if (vertical) clip.left else clip.top
            val high = if (vertical) clip.right else clip.bottom
            if (minOf(p, q) < low || maxOf(p, q) > high) {
                if (maxOf(p, q) + radius <= low || minOf(p, q) - radius >= high) return
                // The clip cuts across the centre line or leaves only an edge of the ink.
                throw PDFParseError(Code.unsupported, stage = Stage.clippingBounds, branch = Branch.b010)
            }
        }
        rules += if (vertical) PDFRule(centre, start, centre, end) else PDFRule(start, centre, end, centre)
        if (rules.size > 100_000) throw PDFParseError(Code.limit, branch = Branch.b351)
    }

    private fun bounds(path: List<PDFPoint>): PDFBox? {
        consumePaintWork()
        if (path.isEmpty()) return null
        repeat(path.size) { consumePaintWork() }
        return PDFBox(path.minOf { it.x }, path.minOf { it.y }, path.maxOf { it.x }, path.maxOf { it.y })
    }

    private fun paint(fill: Boolean, stroke: Boolean, clip: PDFBox?, strokeRadius: Double) {
        check()
        val boxes = if (fill) paths.map { bounds(it) } else emptyList()
        if (fill) collectArrows(boxes)
        for ((index, path) in paths.withIndex()) {
            consumePaintWork()
            if (path.size < 2) continue
            boxes.getOrNull(index)?.let { thinFill(it, clip) }
            if (!stroke) continue
            for (point in 1 until path.size) {
                consumePaintWork()
                line(path[point - 1], path[point], clip, strokeRadius)
            }
        }
        if (dottedRules && fill) dottedFill(boxes.filterNotNull(), clip)
        paths.clear()
    }

    /** One dotted divider is painted at once. Dots that also continue across it are a shaded area, not a divider. */
    private fun dottedFill(boxes: List<PDFBox>, clip: PDFBox?) {
        val dots = boxes.filter { box ->
            val sides = listOf(box.right - box.left, box.bottom - box.top)
            sides.all { it > 0.1 && it <= 2.1 } && abs(sides[0] - sides[1]) < 0.3
        }
        if (dots.size < minimumDots) return
        val across = dotRows(dots) { it.top to it.left }
        val down = dotRows(dots) { it.left to it.top }
        val inRow = across.flatten().toSet()
        val inColumn = down.flatten().toSet()
        for (row in across) if (row.count { it in inColumn } * 2 < row.size) {
            val y = row.map { (it.top + it.bottom) / 2 }.average()
            line(PDFPoint(row.first().left, y), PDFPoint(row.last().right, y), clip, (row[0].bottom - row[0].top) / 2)
        }
        for (column in down) if (column.count { it in inRow } * 2 < column.size) {
            val x = column.map { (it.left + it.right) / 2 }.average()
            line(PDFPoint(x, column.first().top), PDFPoint(x, column.last().bottom), clip, (column[0].right - column[0].left) / 2)
        }
    }

    /** Runs of equal dots on one line, no further apart than twice their size. [place] gives the line and the position on it. */
    private fun dotRows(dots: List<PDFBox>, place: (PDFBox) -> Pair<Double, Double>): List<List<PDFBox>> {
        val lines = mutableListOf<MutableList<PDFBox>>()
        for (dot in dots.sortedBy { place(it).first }) {
            consumePaintWork()
            val line = lines.lastOrNull()
            if (line != null && place(dot).first - place(line.first()).first < 0.2) line += dot else lines += mutableListOf(dot)
        }
        val rows = mutableListOf<MutableList<PDFBox>>()
        for (line in lines) {
            var row = mutableListOf<PDFBox>()
            for (dot in line.sortedBy { place(it).second }) {
                consumePaintWork()
                val last = row.lastOrNull()
                val size = dot.right - dot.left
                if (last != null && place(dot).second - place(last).second - size > size * 2) {
                    rows += row
                    row = mutableListOf()
                }
                row += dot
            }
            rows += row
        }
        return rows.filter { it.size >= minimumDots }
    }

    /** Thin painted rectangles form the grid; broad fills are backgrounds. */
    private fun thinFill(box: PDFBox, clip: PDFBox?) {
        val width = box.right - box.left
        val height = box.bottom - box.top
        if (width <= 2.1 && height > 3) {
            val x = (box.left + box.right) / 2
            line(PDFPoint(x, box.top), PDFPoint(x, box.bottom), clip, width / 2)
        } else if (height <= 2.1 && width > 3) {
            val y = (box.top + box.bottom) / 2
            line(PDFPoint(box.left, y), PDFPoint(box.right, y), clip, height / 2)
        }
    }

    /** An arrow is a narrow stem with a filled triangle at its lower end. */
    private fun collectArrows(boxes: List<PDFBox?>) {
        val stems = boxes.filterIndexed { index, box ->
            box != null && paths[index].size >= 4 && box.right - box.left < 2.1 && box.bottom - box.top > 5
        }.filterNotNull()
        for (path in paths) {
            consumePaintWork()
            val vertices = if (path.size == 4 && path.first() == path.last()) path.dropLast(1) else path
            if (vertices.size != 3) continue
            val (a, b, tip) = vertices.sortedBy { it.y }
            val base = maxOf(a.y, b.y)
            val isHead = abs(a.y - b.y) < 1 && abs(a.x - b.x) in 3.0..12.0 && tip.y - base in 3.0..12.0 &&
                abs(tip.x - (a.x + b.x) / 2) < 1
            if (!isHead) continue
            val matching = stems.filter {
                consumePaintWork()
                abs((it.left + it.right) / 2 - tip.x) < 2 && abs(it.bottom - base) < 2
            }
            matching.singleOrNull()?.let { foundArrows += PDFArrow(tip.x, it.top, tip.y) }
        }
    }

    companion object {
        private const val minimumDots = 8
        private val operandCounts =
            mapOf("q" to 0, "Q" to 0, "cm" to 6, "m" to 2, "l" to 2, "re" to 4, "c" to 6, "v" to 4, "y" to 4) +
                listOf("h", "n", "S", "s", "f", "F", "f*", "B", "B*", "b", "b*").associateWith { 0 }

        /** The number of operands of a path operator handled by [operation], or null. */
        fun operands(name: String): Int? = operandCounts[name]
    }
}
