package jp.n624.takupoke.core.special

import java.time.LocalDate
import jp.n624.takupoke.core.pdf.PDF239Grid
import jp.n624.takupoke.core.pdf.PDF239SchoolParser
import jp.n624.takupoke.core.pdf.PDFBox
import jp.n624.takupoke.core.pdf.PDFGlyph
import jp.n624.takupoke.core.pdf.PDFPageLayout
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.pdf.PDFParseError.Branch
import jp.n624.takupoke.core.pdf.PDFParseError.Code
import jp.n624.takupoke.core.pdf.PDFParseError.Stage
import jp.n624.takupoke.core.pdf.text
import jp.n624.takupoke.core.special.PDF239SpecialScheduleParser.ParsedPage
import jp.n624.takupoke.core.special.PDF239SpecialScheduleParser.Run
import jp.n624.takupoke.core.special.PDF239SpecialScheduleParser.Times
import kotlin.math.abs
import kotlin.math.floor

private val examClassPattern = Regex("[12]年|[1-5]-(?:[1-3]|[A-Z]{2})")

/** A date label and the day it names. */
data class SpecialDateLabel(val run: Run, val day: LocalDate)

/** Headers and ruled date rows of one exam table. */
data class ExamStructure(val periods: List<PDFGlyph>, val names: List<String>, val dates: List<SpecialDateLabel>)

/**
 * Spreadsheet exporters often draw one top edge per cell, not one path
 * across the entire table. Sweep aligned rule segments over period centres.
 */
internal fun examBodyTop(page: PDFPageLayout, periods: List<PDFGlyph>): Double? {
    val first = periods.firstOrNull() ?: return null
    val rules = page.lines.filter { it.horizontal && it.y1 > first.cy }.sortedBy { it.y1 }
    var start = 0
    while (start < rules.size) {
        val y = rules[start].y1
        var end = start + 1
        while (end < rules.size && rules[end].y1 - y <= 0.8) end += 1
        var column = 0
        for (rule in rules.subList(start, end).sortedBy { it.x1 }) {
            if (column == periods.size || rule.x1 - 0.8 > periods[column].cx) break
            while (column < periods.size && periods[column].cx in (rule.x1 - 0.8)..(rule.x2 + 0.8)) column += 1
        }
        if (column == periods.size) return y
        start = end
    }
    return null
}

/** Follows the right border of the date column down from the first date row. */
private fun dateColumnBottom(page: PDFPageLayout, firstRow: PDFBox): Double {
    var bottom = firstRow.top
    for (rule in page.lines.filter { it.vertical && abs(it.x1 - firstRow.right) < 0.8 }.sortedBy { it.y1 }) {
        if (rule.y1 <= bottom + 0.8 && rule.y2 > bottom) bottom = rule.y2
    }
    return bottom
}

private fun adjoin(rows: List<PDFBox>): Boolean = rows.zipWithNext().all { (a, b) -> abs(a.bottom - b.top) <= 1 }

internal fun examRowsReachBoundaries(page: PDFPageLayout, periods: List<PDFGlyph>, rows: List<PDFBox>): Boolean {
    if (periods.size < 6 || rows.isEmpty()) return false
    val top = examBodyTop(page, periods) ?: return false
    return abs(rows.first().top - top) <= 1 &&
        abs(rows.last().bottom - dateColumnBottom(page, rows.first())) <= 1 && adjoin(rows)
}

fun PDF239SpecialScheduleParser.examStructure(page: PDFPageLayout, schoolYear: Int, pageNumber: Int): ExamStructure {
    fun unsupported(stage: Stage, branch: Branch) =
        PDFParseError(Code.unsupported, page = pageNumber, stage = stage, branch = branch)
    fun ambiguous(stage: Stage, branch: Branch) =
        PDFParseError(Code.ambiguous, page = pageNumber, stage = stage, branch = branch)

    val periods = periodHeader(page, sequence = "123456")
    val headerY = periods[0].cy
    val labels = runs(page.glyphs.filter { it.cy < headerY - 3 && it.cy > headerY - page.height / 10 })
        .filter { examClassPattern.matches(it.text) }.sortedBy { it.cx }
    if (labels.size != periods.size / 6) throw unsupported(Stage.classLabel, Branch.b404)
    val names = labels.map { if (it.text.endsWith("年")) "AI_" + it.text.take(1) else it.text.replace("-", "_") }

    val firstStep = periods[1].cx - periods[0].cx
    val lastStep = periods.last().cx - periods[periods.size - 2].cx
    val bodyBottom = page.lines.filter {
        it.vertical && it.x1 >= periods[0].cx - firstStep && it.x1 <= periods.last().cx && it.y2 > headerY
    }.maxOfOrNull { it.y2 } ?: throw unsupported(Stage.gridRow, Branch.b429)
    val dates = runs(page.glyphs.filter { it.cy > headerY + 5 && it.cy < bodyBottom })
        .filter { it.cx < periods[0].cx }
        .mapNotNull { run -> date(run.text, schoolYear, slash = false)?.let { SpecialDateLabel(run, it) } }
        .sortedBy { it.run.cy }
    if (dates.isEmpty() || dates.size > 31 || dates.distinctBy { it.day }.size != dates.size) {
        throw unsupported(Stage.calendarDates, Branch.b403)
    }
    val grid = PDF239Grid(page)
    val rows = dates.map { grid.box(it.run.cx, it.run.cy) }
    for ((label, row) in dates.zip(rows)) {
        // The whole cell, so a range or a remark next to the date is not ignored.
        val text = PDF239SchoolParser.key(grid.timetableRows(row).flatten().text())
        if (date(text, schoolYear, slash = false) != label.day) throw ambiguous(Stage.calendarDates, Branch.b438)
    }
    // A separate notes or clock table lower on the page must not extend the lesson body.
    val tableBottom = dateColumnBottom(page, rows[0])
    val left = periods[0].cx - firstStep / 2
    val right = periods.last().cx + lastStep / 2
    val bodyTop = examBodyTop(page, periods) ?: rows[0].top
    val body = page.glyphs.filter {
        left < it.cx && it.cx < right && bodyTop < it.cy && it.cy < tableBottom
    }
    if (!adjoin(rows) || !body.all { glyph -> rows.any { it.top < glyph.cy && glyph.cy < it.bottom } }) {
        throw ambiguous(Stage.calendarDates, Branch.b430)
    }
    if (!examRowsReachBoundaries(page, periods, rows)) throw ambiguous(Stage.calendarDates, Branch.b435)
    for ((column, label) in labels.withIndex()) {
        val xs = periods.subList(column * 6, column * 6 + 6).map { it.cx }
        val increasing = xs.zipWithNext().all { (a, b) -> a < b }
        if (!increasing || label.cx !in (xs[0] - (xs[1] - xs[0]) / 2)..(xs[5] + (xs[5] - xs[4]) / 2)) {
            throw ambiguous(Stage.classLabel, Branch.b431)
        }
    }
    return ExamStructure(periods, names, dates)
}

/** The distinct ruled boxes that cover period position [x] from the top to the bottom of [row]. */
internal fun boxesInRow(page: PDFPageLayout, grid: PDF239Grid, row: PDFBox, x: Double): Set<PDFBox> {
    val cuts = page.lines.filter {
        it.horizontal && it.x1 - 0.5 <= x && x <= it.x2 + 0.5 && row.top + 1 < it.y1 && it.y1 < row.bottom - 1
    }.map { floor(it.y1 * 100 + 0.5) / 100 }.distinct().sorted()
    val edges = listOf(row.top) + cuts + row.bottom
    return edges.zipWithNext().filter { (top, bottom) -> bottom - top >= 2 }
        .mapTo(linkedSetOf()) { (top, bottom) -> grid.box(x, (top + bottom) / 2) }
}

/** A clip can interrupt a divider at the exact height used to look up a cell. */
internal class ExamDividers(page: PDFPageLayout, private val pageNumber: Int) {
    private val verticals = page.lines.filter { it.vertical }.sortedBy { it.y1 }

    fun cell(x: Double, box: PDFBox): PDFBox {
        val rules = verticals.filter {
            it.x1 in box.left..box.right && it.y1 < box.bottom - 0.8 && it.y2 > box.top + 0.8
        }
        fun ambiguous(): Nothing = throw PDFParseError(Code.ambiguous, page = pageNumber, stage = Stage.gridCell)
        if (rules.any { abs(it.x1 - x) <= 0.5 }) ambiguous()
        fun edge(position: Double?): Double {
            if (position == null) ambiguous()
            var reached = box.top
            var missing = 0.0
            for (rule in rules) {
                if (rule.x1 != position) continue
                if (reached == box.top && rule.y1 > box.top + 0.8) ambiguous()
                missing += maxOf(0.0, rule.y1 - reached)
                reached = maxOf(reached, rule.y2)
            }
            // Only join aligned strokes reaching both borders with at most two points missing in total.
            if (reached < box.bottom - 0.8 || missing + maxOf(0.0, box.bottom - reached) > 2) ambiguous()
            return position
        }
        val left = edge(rules.filter { it.x1 < x - 0.5 }.maxOfOrNull { it.x1 })
        val right = edge(rules.filter { it.x1 > x + 0.5 }.minOfOrNull { it.x1 })
        return box.copy(left = left, right = right)
    }
}

/** Whether the inspected boxes leave no gap in this row, so that a blank slot is proven to be blank. */
internal fun coversTableRow(
    page: PDFPageLayout,
    row: PDFBox,
    headings: List<PDFGlyph>,
    regions: Set<PDFBox>,
): Boolean {
    val last = headings.lastOrNull() ?: return false
    val right = PDF239SchoolParser.rightTableEdge(page, row, last.cx) ?: return false
    return PDF239SchoolParser.coversFullRow(row, row.right, right, regions)
}

fun PDF239SpecialScheduleParser.parseExamPage(
    page: PDFPageLayout,
    schoolYear: Int,
    pageNumber: Int,
    times: Times,
    check: () -> Unit,
): ParsedPage {
    val (periods, names, dates) = examStructure(page, schoolYear, pageNumber)
    val grid = PDF239Grid(page)
    val dividers = ExamDividers(page, pageNumber)
    val result = mutableListOf<SpecialScheduleLesson>()
    var fullScopeProven = true
    for ((run, day) in dates) {
        check()
        val row = grid.box(run.cx, run.cy)
        val rowRegions = mutableSetOf<PDFBox>()
        for ((column, name) in names.withIndex()) {
            val periodXs = periods.subList(column * 6, column * 6 + 6).map { it.cx }
            for (period in 1..6) {
                val x = periodXs[period - 1]
                val boxes = boxesInRow(page, grid, row, x).map { dividers.cell(x, it) }
                for (box in boxes) {
                    val leavesRow = box.top < row.top - 0.8 || box.bottom > row.bottom + 0.8
                    val reachesOtherClass = periods.withIndex().any { (index, glyph) ->
                        index / 6 != column && box.left + 0.5 < glyph.cx && glyph.cx < box.right - 0.5
                    }
                    if (leavesRow || reachesOtherClass) {
                        throw PDFParseError(
                            Code.ambiguous, page = pageNumber, stage = Stage.gridCell, branch = Branch.b432,
                        )
                    }
                    result += lessons(page, box, day, name, period, periodXs, times, pageNumber)
                }
                rowRegions += boxes
            }
        }
        fullScopeProven = fullScopeProven && coversTableRow(page, row, periods, rowRegions)
    }
    return ParsedPage(dates.map { it.day.toString() }, names, result, fullScopeProven)
}
