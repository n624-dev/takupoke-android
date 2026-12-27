package jp.n624.takupoke.core.pdf

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Finds the dividers that a page draws as rows of small filled squares. */
internal class PDFDottedRules(private val work: () -> Unit) {
    /** [uncertain] when a clip leaves open how much of the row is seen. */
    class Row(val rule: PDFRule, val reach: Double, val uncertain: Boolean = false)

    private class Dots(val first: PDFBox, val last: PDFBox)

    /** The rows of squares among the shapes of one fill. */
    fun rows(shapes: List<PDFBox>): List<Row> {
        val dots = shapes.filter { box ->
            val sides = listOf(box.right - box.left, box.bottom - box.top)
            sides.all { it > 0.1 && it <= 2.1 } && abs(sides[0] - sides[1]) < 0.3
        }
        if (dots.size < minimumDots) return emptyList()
        val across = runs(dots, { it.top }, { it.left }).map { row ->
            val y = (row.first.top + row.first.bottom) / 2
            Row(PDFRule(row.first.left, y, row.last.right, y), (row.first.right - row.first.left) / 2)
        }
        val down = runs(dots, { it.left }, { it.top }).map { row ->
            val x = (row.first.left + row.first.right) / 2
            Row(PDFRule(x, row.first.top, x, row.last.bottom), (row.first.right - row.first.left) / 2)
        }
        return across + down
    }

    /**
     * The rows that divide a cell: both ends reach a solid rule of [table]. All rows and rules of the page must be
     * known. A row under a text ends inside the cell, and rows beside each other are a shaded area.
     */
    fun dividers(rows: List<Row>, table: List<PDFRule>): List<Row> {
        val across = single(rows.filter { it.rule.horizontal }, { it.y1 }, { it.x1 }, { it.x2 })
        val down = single(rows.filter { it.rule.vertical }, { it.x1 }, { it.y1 }, { it.y2 })
        val vertical = table.filter { it.vertical }.sortedBy { it.x1 }
        val horizontal = table.filter { it.horizontal }.sortedBy { it.y1 }
        fun meetsVertical(x: Double, y: Double) = meets(vertical, x, y, { it.x1 }, { it.y1 }, { it.y2 })
        fun meetsHorizontal(x: Double, y: Double) = meets(horizontal, y, x, { it.y1 }, { it.x1 }, { it.x2 })
        return across.filter { with(it.rule) { meetsVertical(x1, y1) && meetsVertical(x2, y1) } } +
            down.filter { with(it.rule) { meetsHorizontal(x1, y1) && meetsHorizontal(x1, y2) } }
    }

    /** Whether one of the [rules], sorted by [place], passes [position] at [along]. */
    private fun meets(
        rules: List<PDFRule>, position: Double, along: Double,
        place: (PDFRule) -> Double, start: (PDFRule) -> Double, end: (PDFRule) -> Double,
    ): Boolean {
        var index = -rules.binarySearch { if (place(it) < position - reachOfEnds) -1 else 1 } - 1
        while (index < rules.size && place(rules[index]) <= position + reachOfEnds) {
            work()
            if (along in start(rules[index]) - reachOfEnds..end(rules[index]) + reachOfEnds) return true
            index += 1
        }
        return false
    }

    /**
     * The rows with no other row beside them. Two dividers of one cell have at least a line of text between them;
     * dividers of neighbouring cells can overlap a little at the rule between the cells.
     */
    private fun single(
        rows: List<Row>, line: (PDFRule) -> Double, start: (PDFRule) -> Double, end: (PDFRule) -> Double,
    ): List<Row> {
        val sorted = rows.sortedBy { line(it.rule) }
        val beside = mutableSetOf<Int>()
        for ((index, row) in sorted.withIndex()) for (next in index + 1 until sorted.size) {
            work()
            val other = sorted[next].rule
            val distance = line(other) - line(row.rule)
            if (distance > max(row.reach * 6 + 0.2, 4.0)) break
            val shared = min(end(row.rule), end(other)) - max(start(row.rule), start(other))
            if (distance >= 0.2 && shared > reachOfEnds * 2) {
                beside += index
                beside += next
            }
        }
        return sorted.filterIndexed { index, _ -> index !in beside }
    }

    /** Runs of dots on one line whose gaps are at most twice the size of a dot. */
    private fun runs(dots: List<PDFBox>, line: (PDFBox) -> Double, position: (PDFBox) -> Double): List<Dots> {
        val lines = mutableListOf<MutableList<PDFBox>>()
        for (dot in dots.sortedBy(line)) {
            work()
            val last = lines.lastOrNull()
            if (last != null && line(dot) - line(last.first()) < 0.2) last += dot else lines += mutableListOf(dot)
        }
        val runs = mutableListOf<MutableList<PDFBox>>()
        for (group in lines) {
            var run = mutableListOf<PDFBox>()
            runs += run
            for (dot in group.sortedBy(position)) {
                work()
                val last = run.lastOrNull()
                val size = dot.right - dot.left
                if (last != null && position(dot) - position(last) - size > size * 2 + 0.05) {
                    run = mutableListOf()
                    runs += run
                }
                run += dot
            }
        }
        return runs.filter { it.size >= minimumDots }.map { Dots(it.first(), it.last()) }
    }

    private companion object {
        const val minimumDots = 8

        /** How far from the table's rule a divider can end: less than one square, its gap and half the rule. */
        const val reachOfEnds = 2.2
    }
}
