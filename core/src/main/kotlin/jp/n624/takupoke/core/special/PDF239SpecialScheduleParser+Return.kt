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
import jp.n624.takupoke.core.timetable.TimetableSchedule
import kotlin.math.abs

private val returnGradePattern = Regex("[1-5]|AI")
private val returnClassPattern = Regex("[1-3]|CN|ES|IT")
// A line can end inside the note, also between the two digits of a number.
private val ordinaryRange = "日は通常の授業日どおりの授業時間".toList().joinToString("\n*").let { ending ->
    val number = "([0-9](?:\n*[0-9])?)"
    Regex("(?:([0-9])\n+)?([0-9]{1,2})\n*月\n*$number\n*日\n*~\n*$number\n*$ending")
}
private val headingClockPattern = Regex("[0-9]{1,2}[:：][0-9]{2}")
internal val periodAnnotationPattern = Regex("[1-8]コマ(?:目)?(?:\\([^\\r\\n]*\\))?")

/** First y below the return table's headings, and the glyphs of a second heading band above it. */
data class ReturnContentBand(val top: Double, val headings: List<PDFGlyph>)

/**
 * Matches printed grade bands to the independently identified class labels.
 * Some exports rule each individual row even when the grade is printed once.
 */
internal fun returnGrades(grades: List<Run>, classes: List<Run>, page: PDFPageLayout): List<Run>? {
    val owners = mutableListOf<Run>()
    for (grade in grades.sortedBy { it.cy }) {
        val rules = page.lines.filter { it.horizontal && grade.cx in (it.x1 - 0.8)..(it.x2 + 0.8) }.map { it.y1 }
        fun members(y: Double): List<Int> {
            val top = rules.filter { it < y - 0.5 }.maxOrNull() ?: return emptyList()
            val bottom = rules.filter { it > y + 0.5 }.minOrNull() ?: return emptyList()
            return classes.indices.filter { top < classes[it].cy && classes[it].cy < bottom }
        }

        val labelledBand = members(grade.cy)
        if (labelledBand.size > 1) {
            // Physical bounds establish membership without a fixed class list.
            if (labelledBand != List(labelledBand.size) { owners.size + it }) return null
            repeat(labelledBand.size) { owners.add(grade) }
        } else {
            // Unmerged printouts label just one row of each three-row grade
            // (two for the advanced course). Confirm a rule around every row.
            val group = owners.size until owners.size + (if (grade.text == "AI") 2 else 3)
            if (group.last >= classes.size || labelledBand.size != 1 || labelledBand[0] !in group) return null
            if (!group.all { members(classes[it].cy) == listOf(it) }) return null
            repeat(group.count()) { owners.add(grade) }
        }
    }
    return owners.takeIf { it.size == classes.size }
}

/**
 * A complete line uses every group, so even one date below it would duplicate a group.
 * Only the nearest line can qualify. Keep the reader's original search band free of
 * competing dates even when they are above that line.
 */
internal fun <T> returnDateHeadings(candidates: List<T>, bandTop: Double, cy: (T) -> Double): List<T> {
    val nearest = candidates.maxOfOrNull(cy) ?: return emptyList()
    val line = candidates.filter { nearest - cy(it) <= 2 }
    if (candidates.any { cy(it) > bandTop && nearest - cy(it) > 2 }) return emptyList()
    return line
}

/** The period numbers may be off centre. Look for each separator between the
 * adjoining periods, including tables whose verticals start below the numbers. */
internal fun returnDayEdges(grid: PDF239Grid, periods: List<PDFGlyph>, dateY: Double): List<Double> {
    val header = periods.first().cy
    val top = grid.rules(header, grid.page.height).firstOrNull {
        grid.inspect()
        periods.first().cx in it.x1..it.x2
    }?.y1 ?: header
    val borders = grid.page.lines.filter {
        grid.inspect()
        it.vertical && (it.y1 <= top + 0.8 && it.y2 >= header - 0.8 || dateY in it.y1..it.y2)
    }
    return (0..5).map { day ->
        val index = day * 8
        val before = periods.getOrNull(index - 1)?.cx ?: (2 * periods[0].cx - periods[1].cx)
        val after = periods.getOrNull(index)?.cx ?: (2 * periods.last().cx - periods[periods.lastIndex - 1].cx)
        val middle = (before + after) / 2
        borders.asSequence().filter {
            grid.inspect()
            before < it.x1 && it.x1 < after
        }.minByOrNull { abs(it.x1 - middle) }?.x1 ?: middle
    }
}

fun PDF239SpecialScheduleParser.parseReturnPage(
    page: PDFPageLayout,
    schoolYear: Int,
    times: Times,
    geometry: PDFReturnGeometryRecorder? = null,
    check: () -> Unit,
): ParsedPage {
    fun unsupported(stage: Stage, branch: Branch) =
        PDFParseError(Code.unsupported, page = 1, stage = stage, branch = branch)
    fun ambiguous(stage: Stage, branch: Branch) =
        PDFParseError(Code.ambiguous, page = 1, stage = stage, branch = branch)

    val periods = periodHeader(page, sequence = "12345678", repeats = 5)
    val headerY = periods[0].cy
    val step = periods[1].cx - periods[0].cx
    if (step <= 5) throw unsupported(Stage.periodHeading, Branch.b402)
    val candidates = runs(page.glyphs.filter { it.cy < headerY })
        .mapNotNull { run -> date(run.text, schoolYear, slash = true)?.let { SpecialDateLabel(run, it) } }
    val dates = returnDateHeadings(candidates, headerY - page.height / 20) { it.run.cy }.sortedBy { it.run.cx }
    if (dates.size != 5 || dates.distinctBy { it.day }.size != 5) throw unsupported(Stage.calendarDates, Branch.b401)
    val grid = PDF239Grid(page, check)
    val edges = returnDayEdges(grid, periods, dates.first().run.cy)
    for ((index, label) in dates.withIndex()) {
        if (label.run.box.left < edges[index] || label.run.box.right > edges[index + 1]) {
            throw unsupported(Stage.calendarDates, Branch.b401)
        }
    }
    if (!namesDedicatedDay(page, dates.map { it.day })) throw unsupported(Stage.periodHeading, Branch.b400)
    val ordinaryTimes = Times(
        single = TimetableSchedule.normalPeriodTimes.withIndex().associate { (index, time) -> index + 1 to time },
        consecutive = emptyMap(),
    )
    val leftColumns = runs(
        page.glyphs.filter {
            it.cx < periods[0].cx - step * 0.15 && it.cy > headerY + 5 && it.cy < page.height * 0.7
        },
    )
    val gradeMax = periods[0].cx - step * 0.8
    val grades = leftColumns.filter { it.cx < gradeMax && returnGradePattern.matches(it.text) }
    val classRuns = leftColumns.filter { it.cx >= gradeMax && returnClassPattern.matches(it.text) }.sortedBy { it.cy }
    if (grades.size != 6 || classRuns.size != 17) throw unsupported(Stage.classLabel, Branch.b399)

    val dividers = SpecialDividers(page, 1, isReturn = true)
    val firstClass = classRuns[0]
    val firstClassCell = grid.box(firstClass.cx, firstClass.cy)
    val gradeOwners = returnGrades(grades, classRuns, page)
    if (gradeOwners == null) {
        val farFromGrade = classRuns.any { row -> grades.none { abs(it.cy - row.cy) < step * 2.5 } }
        throw ambiguous(Stage.gradeLabel, if (farFromGrade) Branch.b398 else Branch.b436)
    }
    val classRows = returnClassRows(page, grid, classRuns, periods, gradeOwners)
    val (contentTop, lowerHeadings) = returnContentBand(grid, firstClass, classRows.first(), periods, check)
    val seenClasses = mutableSetOf<String>()
    val result = mutableListOf<SpecialScheduleLesson>()
    var fullScopeProven = true
    for ((classIndex, run) in classRuns.withIndex()) {
        check()
        val grade = gradeOwners[classIndex]
        val name = grade.text + "_" + run.text
        if (!seenClasses.add(name)) throw ambiguous(Stage.duplicateClass, Branch.b397)
        val row = classRows[classIndex]
        val rowRegions = mutableSetOf<PDFBox>()
        for ((dayIndex, label) in dates.withIndex()) {
            // Only the first printed column uses the times of the document.
            val dayTimes = if (dayIndex == 0) times else ordinaryTimes
            val periodXs = periods.subList(dayIndex * 8, dayIndex * 8 + 8).map { it.cx }
            for (period in 1..8) {
                val target = geometry?.takeIf {
                    it.className == name && it.date == label.day.toString() && it.period == period
                }
                val x = periodXs[period - 1]
                val boxes = boxesInRow(page, grid, row, x).map { dividers.cell(x, it) }
                for (box in boxes) {
                    target?.begin(
                        page = page, firstClass = firstClass.box, firstClassCell = firstClassCell,
                        label = run.box, grade = grade.box, row = row, original = box, classRow = classIndex + 1,
                        contentTop = contentTop, headings = periods + lowerHeadings, periodXs = periodXs,
                    )
                    result += lessons(
                        grid, box, label.day, name, period, periodXs, dayTimes, pageNumber = 1,
                        contentTop = contentTop, geometry = target, dayIndex = dayIndex,
                    )
                }
                rowRegions += boxes
            }
        }
        fullScopeProven = fullScopeProven && coversTableRow(page, row, periods, rowRegions)
    }
    return ParsedPage(dates.map { it.day.toString() }, seenClasses.sorted(), result, fullScopeProven)
}

/**
 * A divider can cross both the class label and every period. When that leaves lessons between
 * two possible class boundaries, the grade column must independently identify the boundary.
 */
internal fun returnClassRows(
    page: PDFPageLayout, grid: PDF239Grid, classes: List<Run>, periods: List<PDFGlyph>, grades: List<Run>,
): List<PDFBox> {
    val rows = classes.map { grid.box(it.cx, it.cy) }.toMutableList()
    val rules = page.lines.filter { it.horizontal }

    // Exports interrupt a row border at the thick lines between the days, so each day is followed on its own.
    fun endsRow(y: Double): Boolean {
        val border = rules.filter { abs(it.y1 - y) <= 0.5 }.sortedBy { it.x1 }
        return periods.chunked(8).all { day ->
            var reached = day.first().cx
            for (rule in border) if (rule.x1 <= reached + 2) reached = maxOf(reached, rule.x2)
            reached >= day.last().cx
        }
    }

    fun ambiguous(): Nothing = throw PDFParseError(Code.ambiguous, page = 1, stage = Stage.classLabel, branch = Branch.b399)

    fun gradeRules(index: Int) = rules.filter { grades[index].cx in (it.x1 - 0.8)..(it.x2 + 0.8) }.map { it.y1 }

    fun completeBorder(index: Int, y: Double) = rules.any {
        abs(it.y1 - y) <= 0.5 && classes[index].cx in (it.x1 - 0.8)..(it.x2 + 0.8)
    } && endsRow(y)

    fun content(row: PDFBox, top: Double, bottom: Double): List<PDFGlyph> {
        if (bottom <= top) return emptyList()
        val right = grid.column(periods.last().cx, (row.top + row.bottom) / 2).right
        return grid.glyphs(top, bottom).filter { row.right < it.cx && it.cx < right && it.text.isNotBlank() }
    }

    /** Whether a lesson between two rows is read for neither class, or for only one where its owner is uncertain. */
    fun losesLesson(row: PDFBox, top: Double, bottom: Double): Boolean {
        fun reach(cell: PDFBox) = (cell.top <= top - 2) to (cell.bottom >= bottom + 2)
        val cells = periods.map { grid.box(it.cx, (top + bottom) / 2) }
        val single = cells.filter { cell -> reach(cell).let { it.first != it.second } }
        val mixed = single.any { reach(it).first } && single.any { reach(it).second }
        if (mixed && single.any { cell -> grid.glyphs(cell).any { it.text.isNotBlank() } }) return true
        return content(row, top, bottom).any { reach(grid.box(it.cx, it.cy)) == (false to false) }
    }

    val first = rows.first()
    if (!endsRow(first.top)) {
        val edges = rules.filter {
            classes.first().cx in (it.x1 - 0.8)..(it.x2 + 0.8) && periods.first().cy < it.y1 && it.y1 <= first.top
        }.map { it.y1 }.distinct().sortedDescending()
        val top = edges.firstOrNull(::endsRow) ?: ambiguous()
        // The grade can start below the complete border when headings extend into some lesson columns.
        val gradeEdges = gradeRules(0).filter { it in (top - 0.5)..(first.top + 0.5) }
        fun classEdge(y: Double) = edges.firstOrNull { abs(it - y) <= 0.5 } ?: ambiguous()
        var start = gradeEdges.minOrNull()?.let(::classEdge) ?: top
        val divider = gradeEdges.maxOrNull()?.let(::classEdge) ?: start
        if (divider > start + 0.5) {
            // A subdivision may cross the grade too. Only a band of headings can be discarded.
            val right = grid.column(periods.last().cx, classes.first().cy).right
            val upper = PDF239SpecialScheduleParser.runs(grid.glyphs(PDFBox(first.right, start, right, divider)))
            if (upper.any { periodAnnotationPattern.matches(it.text) }) {
                if (upper.any { !periodAnnotationPattern.matches(it.text) }) ambiguous()
                start = divider
            }
        }
        rows[0] = first.copy(top = start)
    }
    // A complete divider may also hide the part above the very first label.
    val leading = content(first, periods.maxOf { it.cy }, rows.first().top)
    if (leading.isNotEmpty()) {
        val top = gradeRules(0).filter { it < classes.first().cy }.maxOrNull() ?: ambiguous()
        // Text above the grade belongs to the headings, unless a complete border makes it a row without a label.
        val border = rules.map { it.y1 }.filter { periods.maxOf { period -> period.cy } < it && it < top - 2 && completeBorder(0, it) }.minOrNull()
        val unnamed = PDF239SpecialScheduleParser.runs(leading.filter { border != null && border < it.cy && it.cy < top })
        if (unnamed.any { !periodAnnotationPattern.matches(it.text) && !headingClockPattern.containsMatchIn(it.text) }) ambiguous()
        if (leading.any { it.cy >= top }) {
            if (!completeBorder(0, top) || !endsRow(first.bottom) || top >= rows.first().top) ambiguous()
            rows[0] = first.copy(top = top)
        }
    }
    for (index in 0 until rows.lastIndex) {
        val (upper, lower) = rows[index] to rows[index + 1]
        if (lower.top <= upper.bottom) continue
        val occupied = content(upper, upper.bottom, lower.top).isNotEmpty()
        if (lower.top - upper.bottom < 2) {
            if (occupied) ambiguous()
            continue
        }
        val borders = rules.filter {
            classes[index].cx in (it.x1 - 0.8)..(it.x2 + 0.8) &&
                upper.bottom - 0.5 <= it.y1 && it.y1 <= lower.top + 0.5
        }.map { it.y1 }.distinct().sorted().filter(::endsRow)
        if (borders.isEmpty()) {
            // Without a complete border the rows stay as printed, if every lesson between them still has its owner.
            if (losesLesson(upper, upper.bottom, lower.top)) ambiguous()
            continue
        }
        if (!occupied) {
            rows[index] = upper.copy(bottom = borders.first())
            rows[index + 1] = lower.copy(top = borders.last())
            continue
        }

        // A grade spanning both labels leaves only the period rules as evidence.
        // Otherwise both grade cells must end and start at the same complete border.
        val upperEnd = gradeRules(index).filter { it > classes[index].cy }.minOrNull() ?: ambiguous()
        val lowerStart = gradeRules(index + 1).filter { it < classes[index + 1].cy }.maxOrNull() ?: ambiguous()
        val boundary = if (upperEnd > classes[index + 1].cy && lowerStart < classes[index].cy) {
            borders.singleOrNull()
        } else {
            borders.singleOrNull { abs(it - upperEnd) <= 0.5 && abs(it - lowerStart) <= 0.5 }
        } ?: ambiguous()
        if (boundary > upper.bottom + 0.5 && !endsRow(upper.top)) ambiguous()
        if (boundary < lower.top - 0.5 && !endsRow(lower.bottom)) ambiguous()
        rows[index] = upper.copy(bottom = boundary)
        rows[index + 1] = lower.copy(top = boundary)
    }
    // Below the last label only the parts of its own cell can follow.
    val last = rows.last()
    if (!endsRow(last.bottom)) {
        rules.filter { it.x1 - 0.8 <= classes.last().cx && classes.last().cx <= it.x2 + 0.8 && it.y1 > last.bottom + 0.5 }
            .map { it.y1 }.sorted().firstOrNull(::endsRow)?.let { rows[rows.lastIndex] = last.copy(bottom = it) }
    }
    val tail = rows.last()
    val bottom = labelColumnBottom(page, tail)
    val edge = gradeRules(rows.lastIndex).filter { it > classes.last().cy }.minOrNull()
    // A ruled box with its own text in the label column is a note below the table.
    val note = grid.glyphs(tail.bottom, bottom).firstOrNull { tail.left < it.cx && it.cx < tail.right && it.text.isNotBlank() }
    val end = if (note == null) maxOf(bottom, edge ?: bottom) else maxOf(tail.bottom, grid.box(note.cx, note.cy).top)
    if (content(tail, tail.bottom, end).isNotEmpty()) {
        if (edge == null || abs(edge - bottom) > 0.8 || !completeBorder(rows.lastIndex, edge) || !endsRow(tail.top)) ambiguous()
        rows[rows.lastIndex] = tail.copy(bottom = edge)
    }
    return rows
}

/** A sign such as ① becomes a plain digit in the compared text but does not belong to the number after it. */
private fun isNumberSign(glyph: PDFGlyph): Boolean =
    glyph.text.codePoints().anyMatch { !Character.isDigit(it) } && PDF239SchoolParser.key(glyph.text).any { it in '0'..'9' }

/** The rows of a note, with a line break where another text begins in the same row. */
private fun noteText(rows: List<List<PDFGlyph>>): String = rows.joinToString("\n") { row ->
    val parts = mutableListOf(mutableListOf<PDFGlyph>())
    for (glyph in row) {
        val last = parts.last().lastOrNull()
        val apart = last != null && glyph.x - last.x - last.width > last.height
        if (apart || last != null && (isNumberSign(last) || isNumberSign(glyph))) parts += mutableListOf<PDFGlyph>()
        parts.last() += glyph
    }
    parts.joinToString("\n") { PDF239SchoolParser.key(it.text()) }
}.replace("～", "~").replace("〜", "~")

/** A date must not be the end of another one, as 2月 is in 12月. 02月 is the same month. */
private fun noteStates(phrase: String, note: String): Boolean =
    Regex("(?<!1)" + phrase.toList().joinToString("\n*") { Regex.escape(it.toString()) }).containsMatchIn(note)

internal fun PDF239SpecialScheduleParser.states(phrase: String, rows: List<List<PDFGlyph>>): Boolean =
    noteStates(phrase, noteText(rows))

/** The notes must bind the printed clock chart to the first column and normal times to the others. */
private fun namesDedicatedDay(page: PDFPageLayout, days: List<LocalDate>): Boolean {
    val note = noteText(PDF239Grid.rows(page.glyphs))
    val special = days.first()
    if (!noteStates("${special.monthValue}月${special.dayOfMonth}日の時間割は以下のとおり", note)) return false
    val ordinary = days.drop(1)
    val ranges = ordinaryRange.findAll(note).toList()
    return ranges.isNotEmpty() && ranges.all { range ->
        val (wrapped, month, start, end) = range.destructured
        val months = listOf(month.toInt(), (wrapped + month).toInt())
        val interval = start.replace("\n", "").toInt()..end.replace("\n", "").toInt()
        interval.first >= 1 && interval.last <= ordinary.first().lengthOfMonth() &&
            ordinary.all { it.monthValue in months && it.dayOfMonth in interval }
    }
}

/**
 * The class-label cell can extend upwards through a second header band.
 * Use its actual lower rule only when it crosses all period columns and
 * the intervening band has explicit koma headings in multiple day groups.
 * Other words between these headings belong to the band too, while each stands
 * alone in its column: a lesson has its subject above other lines.
 * This does not filter lesson strings or alter original cell/span geometry.
 */
fun PDF239SpecialScheduleParser.returnContentBand(
    grid: PDF239Grid,
    firstClass: Run,
    classCell: PDFBox,
    periods: List<PDFGlyph>,
    check: () -> Unit,
): ReturnContentBand {
    val page = grid.page
    val unchanged = ReturnContentBand(classCell.top, emptyList())
    val (firstColumn, lastColumn) = try {
        listOf(periods.first(), periods.last()).map { grid.column(it.cx, firstClass.cy) }
    } catch (error: PDFParseError) {
        if (error.code != Code.unsupported) throw error
        return unchanged
    }
    // Use the first strokes below the headings. A later lesson divider cannot
    // supply a missing part of the separator or absorb lesson text into the band.
    val rules = page.lines.filter {
        it.horizontal && classCell.top + 0.3 < it.y1 && it.y1 < firstClass.box.top &&
            it.x2 > firstColumn.left && it.x1 < lastColumn.right
    }
    val top = rules.minOfOrNull { it.y1 } ?: return unchanged
    val parts = rules.filter { it.y1 <= top + 0.5 }
    if (parts.minOf { it.x1 } > firstColumn.left + 0.8 || parts.maxOf { it.x2 } < lastColumn.right - 0.8) return unchanged
    val bottom = parts.maxOf { it.y1 }
    check()
    val glyphs = grid.glyphs(PDFBox(firstColumn.left, classCell.top, lastColumn.right, bottom))
    val labels = runs(glyphs)
    val (headings, others) = labels.partition { periodAnnotationPattern.matches(it.text) }
    if (others.size >= headings.size && others.isNotEmpty()) return unchanged
    if (others.any { other -> labels.any { it !== other && it.box.left < other.box.right && other.box.left < it.box.right } }) {
        return unchanged
    }
    val days = headings.map { run -> periods.indices.minBy { abs(periods[it].cx - run.cx) } / 8 }
    if (days.distinct().size > 1) return ReturnContentBand(bottom, glyphs)
    return unchanged
}
