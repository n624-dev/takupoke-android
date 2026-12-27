package jp.n624.takupoke.core.recovery

import jp.n624.takupoke.core.common.iso8601
import jp.n624.takupoke.core.pdf.PDF239Grid
import jp.n624.takupoke.core.pdf.PDF239WeeklyGeometry
import jp.n624.takupoke.core.pdf.PDFBox
import jp.n624.takupoke.core.pdf.PDFGlyph
import jp.n624.takupoke.core.pdf.PDFPageLayout
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.pdf.PDFParseError.Code
import jp.n624.takupoke.core.pdf.PDFParseError.Stage
import jp.n624.takupoke.core.pdf.bounds
import jp.n624.takupoke.core.special.PDF239SpecialScheduleParser
import jp.n624.takupoke.core.special.examRowsReachBoundaries
import jp.n624.takupoke.core.special.returnClassRows
import jp.n624.takupoke.core.special.returnContentBand
import jp.n624.takupoke.core.special.returnDateHeadings
import jp.n624.takupoke.core.special.returnDayEdges
import jp.n624.takupoke.core.special.withSpecialScheduleRules
import kotlin.math.abs

internal fun recoveryBox(box: PDFBox) = RecoveryBox(box.left, box.top, box.right - box.left, box.bottom - box.top)

/** One page while it is read: the characters already used and its headings. */
internal class RecoverySheet(page: PDFPageLayout, val number: Int, kind: RecoveryDocumentKind, check: () -> Unit) {
    class Axis(val value: String, val ids: List<String>, val region: RecoveryHeaderRegion, val position: Double, val row: PDFBox? = null)

    val page = if (kind == RecoveryDocumentKind.timetable) page else page.withSpecialScheduleRules()
    val tableGrid = PDF239Grid(this.page, check)
    val grid = RecoveryGrid(
        this.page, check, number.takeIf { kind != RecoveryDocumentKind.timetable }, isReturn = kind == RecoveryDocumentKind.`return`,
    )
    val used = mutableSetOf<Int>()
    val index = page.glyphs.indices.groupBy {
        if (it % 128 == 0) check()
        identity(page.glyphs[it])
    }
    var periods = emptyList<PDFGlyph>()
    val periodIds = mutableListOf<String>()
    val horizontal = mutableListOf<Axis>()
    val vertical = mutableListOf<Axis>()
    val headerY: Double get() = periods[0].cy
    val remaining: List<PDFGlyph> get() = page.glyphs.filterIndexed { index, _ -> index !in used }

    fun above(box: RecoveryBox) = RecoveryHeaderRegion(number, box, RecoveryHeaderAxis.above)
    fun left(box: RecoveryBox) = RecoveryHeaderRegion(number, box, RecoveryHeaderAxis.left)

    data class Identity(val text: String, val x: Double, val y: Double, val order: Int?)

    companion object {
        fun identity(glyph: PDFGlyph) = Identity(glyph.text, glyph.x, glyph.y, glyph.sourceOrder)
    }
}

/**
 * Reads a table the normal parser refused, and records where every character of the page belongs. Nothing is guessed:
 * a page without separate class, date, period and field boundaries, or with one unassigned character, is refused.
 */
internal class RecoveryDocumentBuilder private constructor(
    val kind: RecoveryDocumentKind,
    /** One weekday per page in one closed table, tried only after the usual period heading is missing. */
    val genericRuled: Boolean,
    private val hash: String,
    val work: RecoveryValidationWork,
    private val check: () -> Unit,
) {
    class Heading(val glyphs: List<PDFGlyph>) {
        val box = RecoveryStructure.bounds(glyphs)
        val key = RecoveryText.key(RecoveryText.joined(glyphs))
        val cx get() = box.x + box.width / 2
        val cy get() = box.y + box.height / 2
    }

    private class RuledHeaders(val periods: List<PDFGlyph>, val day: Heading, val weekday: String, val dayBand: PDFBox, val classes: List<RuledClass>)
    private class RuledClass(val heading: Heading, val value: String, val row: PDFBox)

    val periodCount = if (kind == RecoveryDocumentKind.exam) 6 else 8
    val sources = mutableListOf<RecoverySource>()
    val positions = mutableMapOf<String, Int>()
    val cells = mutableListOf<RecoveryCell>()
    val dayEvidence = sortedMapOf<String, MutableList<String>>()
    val classEvidence = sortedMapOf<String, MutableList<String>>()
    val periodEvidence = sortedMapOf<String, MutableList<String>>()
    val unresolvedCellIds = mutableSetOf<String>()
    private val yearEvidence = mutableListOf<String>()
    private val termEvidence = mutableListOf<String>()
    private val annotations = mutableListOf<RecoveryAnnotation>()
    private val cellReader = RecoveryCellReader(this)
    private val clocks = RecoveryClockReader(this)
    private var year: Int? = null
    private var term: String? = null

    companion object {
        fun build(pages: List<PDFPageLayout>, kind: RecoveryDocumentKind, hash: String, check: () -> Unit = {}): RecoveryDocument {
            val work = RecoveryValidationWork(check)
            return try {
                RecoveryDocumentBuilder(kind, false, hash, work, check).read(pages)
            } catch (error: PDFParseError) {
                // A separate layout, read again from the original pages. Ambiguity never leads here.
                val missingHeading = error.code == Code.unsupported && error.stage == Stage.periodHeading
                if (kind != RecoveryDocumentKind.timetable || !missingHeading) throw error
                RecoveryDocumentBuilder(kind, true, hash, work, check).read(pages)
            }
        }

        private val declaredPages = Regex("全([0-9]{1,2})ページ")
        private val examClass = Regex("[1-5][_-](?:[1-3]|CN|ES|IT)|[12]年")
        private val grade = Regex("[1-5]|AI")

        private fun headings(glyphs: List<PDFGlyph>): List<Heading> =
            RecoveryGrid.rows(glyphs).flatMap(RecoveryStructure::groups).map(::Heading)

        private fun weekday(key: String): String? {
            val name = key.replace("曜日", "").replace("曜", "").singleOrNull() ?: return null
            return "月火水木金".indexOf(name).takeIf { it >= 0 }?.let { (it + 1).toString() }
        }

        private fun middle(row: List<PDFGlyph>) = row.sumOf { it.cy } / row.size

        fun slots(classes: List<String>, days: List<String>, periodCount: Int): List<RecoverySlot> =
            classes.flatMap { name -> days.flatMap { day -> (1..periodCount).map { RecoverySlot(name, day, it) } } }
    }

    /** Claims characters. Each one can be claimed once, and two identical characters at one place are refused. */
    fun add(sheet: RecoverySheet, glyphs: List<PDFGlyph>, cellId: String = ""): String {
        if (glyphs.isEmpty()) throw ambiguous()
        val identities = glyphs.map(RecoverySheet::identity).toSet()
        if (identities.size != glyphs.size) throw ambiguous(Stage.textOrder)
        val indices = identities.flatMap { sheet.index[it].orEmpty() }
        if (indices.size != glyphs.size || indices.any { it in sheet.used }) throw ambiguous(Stage.textOrder)
        sheet.used += indices
        val id = "p${sheet.number}-s${sources.size + 1}"
        positions[id] = sources.size
        val first = glyphs[0]
        val box = RecoveryStructure.bounds(glyphs)
        sources += RecoverySource(id, cellId, sheet.number, RecoveryText.joined(glyphs), box, first.sourceLine, first.sourceOrder)
        return id
    }

    fun extract(token: String, row: List<PDFGlyph>, stage: Stage? = null): List<PDFGlyph> {
        val length = RecoveryText.characters(token).size
        if (row.size >= length && row.all { singleCharacter(it.text) }) {
            row.windowed(length).firstOrNull { RecoveryText.joined(it) == token }?.let { return it }
        }
        throw ambiguous(stage)
    }

    private fun read(pages: List<PDFPageLayout>): RecoveryDocument {
        val withinLimits = pages.size in 1..12 && pages.all {
            it.width.isFinite() && it.height.isFinite() && it.width > 0 && it.height > 0 &&
                it.glyphs.size <= 100_000 && it.lines.size <= 100_000
        }
        if (!withinLimits) throw overLimit()
        pages.forEachIndexed { index, page ->
            work.stopIfNeeded()
            page.requireVisibleBounds(check)
            if (kind == RecoveryDocumentKind.exam) requireDeclaredPages(page, pages.size)
            val sheet = RecoverySheet(page, index + 1, kind, check)
            val ruled = if (genericRuled) readRuledHeaders(sheet) else null
            readTitle(sheet, ruled)
            when {
                ruled != null -> addRuledAxes(sheet, ruled)
                kind == RecoveryDocumentKind.exam -> readExamAxes(sheet)
                else -> readWeekDays(sheet)
            }
            if (kind == RecoveryDocumentKind.timetable && ruled == null) {
                readWeeklyTable(sheet)
            } else {
                val contentTop = if (kind == RecoveryDocumentKind.`return`) readReturnClasses(sheet) else null
                cellReader.read(sheet, contentTop)
            }
            if (kind != RecoveryDocumentKind.timetable) clocks.read(sheet)
            readAnnotations(sheet)
            if (sheet.used.size != page.glyphs.size) throw ambiguous()
        }
        val document = document(pages.size)
        if (unresolvedCellIds.size > 32) throw overLimit()
        val errors = RecoveryValidator.inputErrors(document, unresolvedCellIds, RecoveryValidationWork(check))
        if (errors.isNotEmpty()) throw ambiguous(Stage.gridCell)
        if (unresolvedCellIds.isNotEmpty()) throw RecoveryException(RecoveryFailure.RolesUnresolved)
        return document
    }

    private fun document(pageCount: Int): RecoveryDocument {
        val classes = classEvidence.keys.toList()
        val days = dayEvidence.keys.toList()
        fun on(ids: List<String>, page: Int) = ids.any { sources[positions.getValue(it)].page == page }
        val required = if (kind != RecoveryDocumentKind.exam) {
            slots(classes, days, periodCount)
        } else {
            (1..pageCount).flatMap { page ->
                slots(classes.filter { on(classEvidence.getValue(it), page) }, days.filter { on(dayEvidence.getValue(it), page) }, periodCount)
            }
        }
        if (cells.any { it.orderedRowProof != null }) {
            val whole = kind == RecoveryDocumentKind.timetable && classes.toSet() == RecoveryValidator.specialClasses.toSet() &&
                days == listOf("1", "2", "3", "4", "5") && required.size == 680
            if (!whole) throw ambiguous(Stage.classLabel)
        }
        return RecoveryDocument(
            pdfHash = hash, kind = kind, schoolYear = year ?: throw unsupported(Stage.yearHeading), term = term,
            classes = classes, days = days, requiredSlots = required, cells = cells, sources = sources, complete = true,
            yearEvidence = yearEvidence, termEvidence = termEvidence, dayEvidence = dayEvidence, classEvidence = classEvidence,
            periodEvidence = periodEvidence, times = clocks.times, timeEvidence = clocks.timeEvidence,
            normalTimeNoteEvidence = clocks.noteEvidence, clockEvidence = clocks.clockEvidence, spanTimes = clocks.spanTimes,
            explicitSpanTimeKeys = if (kind == RecoveryDocumentKind.timetable) null else clocks.explicitSpans.toList(),
            clockBindings = clocks.bindings, clockReplicas = clocks.replicas, annotations = annotations,
            commonClockEvidence = clocks.commonEvidence, commonClockRegions = clocks.commonRegions,
        )
    }

    private fun requireDeclaredPages(page: PDFPageLayout, count: Int) {
        for (row in RecoveryGrid.rows(page.glyphs.filter { it.cy < page.height / 4 || it.cy > page.height * 0.9 })) {
            val declared = declaredPages.findAll(RecoveryText.key(RecoveryText.joined(row)))
            if (declared.any { it.groupValues[1].toInt() != count }) throw ambiguous(Stage.documentHeading)
        }
    }

    private fun readTitle(sheet: RecoverySheet, ruled: RuledHeaders?) {
        val limit = ruled?.periods?.minOf { it.y } ?: (sheet.page.height / 3)
        val rows = RecoveryGrid.rows(sheet.page.glyphs.filter { it.cy < limit })
        var found = false
        for (row in rows) {
            val raw = RecoveryText.joined(row)
            for (marker in RecoveryText.yearMarkers(raw)) {
                if (year != null && year != marker.year) throw ambiguous(Stage.yearHeading)
                year = marker.year
                found = true
                if (!row.all { singleCharacter(it.text) } || marker.end > row.size) throw ambiguous()
                yearEvidence += add(sheet, row.subList(marker.first, marker.end))
            }
            if (kind != RecoveryDocumentKind.timetable) continue
            for (printed in listOf("前期", "後期").filter { it in raw }) {
                if (term != null && term != printed) throw ambiguous(Stage.documentHeading)
                term = printed
                termEvidence += add(sheet, extract(printed, row, Stage.documentHeading))
            }
        }
        if (!found) throw unsupported(Stage.yearHeading)
        val sequence = (1..periodCount).joinToString("")
        val candidates = if (ruled != null) listOf(ruled.periods) else rows.filter { row ->
            val key = RecoveryText.key(RecoveryText.joined(row))
            key.isNotEmpty() && key.length % periodCount == 0 && key == sequence.repeat(key.length / periodCount)
        }
        val periods = candidates.singleOrNull()
        val wholeWeek = genericRuled || kind == RecoveryDocumentKind.exam || periods?.size == periodCount * 5
        if (periods == null || periods.size % periodCount != 0 || !wholeWeek) throw unsupported(Stage.periodHeading)
        sheet.periods = periods
        periods.forEachIndexed { index, glyph ->
            val id = add(sheet, listOf(glyph))
            sheet.periodIds += id
            periodEvidence.getOrPut("${index % periodCount + 1}") { mutableListOf() } += id
        }
    }

    fun columns(sheet: RecoverySheet, group: Int): List<Double> =
        sheet.periods.subList(group * periodCount, (group + 1) * periodCount).map { it.cx }

    /** The width a day or class heading may use: the period columns below it. */
    private fun headingBand(sheet: RecoverySheet, heading: Heading, edges: List<Double>? = null): RecoveryBox {
        val xs = columns(sheet, sheet.horizontal.size)
        val step = xs[1] - xs[0]
        val band = RecoveryBox(xs[0] - step / 2, heading.box.y, xs.last() - xs[0] + step, heading.box.height)
        if (edges != null) {
            val index = sheet.horizontal.size
            val ruled = RecoveryBox(edges[index], heading.box.y, edges[index + 1] - edges[index], heading.box.height)
            if (!ruled.contains(heading.box)) throw ambiguous()
            // Keep existing evidence regions stable when they already contain the validated date.
            if (!band.contains(heading.box)) return ruled
        }
        if (!band.contains(heading.box)) throw ambiguous()
        return band
    }

    private fun readExamAxes(sheet: RecoverySheet) {
        val page = sheet.page
        val headerY = sheet.headerY
        val labels = headings(page.glyphs.filter { it.cy < headerY - 3 && it.cy > headerY - page.height / 8 })
            .filter { examClass.matches(it.key) }.sortedBy { it.box.x }
        if (labels.size != sheet.periods.size / periodCount) throw unsupported(Stage.classLabel)
        for (heading in labels) {
            val name = if (heading.key.endsWith('年')) "AI_${heading.key[0]}" else heading.key.replace('-', '_')
            val id = add(sheet, heading.glyphs)
            sheet.horizontal += RecoverySheet.Axis(name, listOf(id), sheet.above(headingBand(sheet, heading)), heading.cx)
            classEvidence.getOrPut(name) { mutableListOf() } += id
        }
        val schoolYear = year!!
        val dates = headings(page.glyphs.filter { it.cy > headerY && it.cx < sheet.periods[0].cx })
            .mapNotNull { heading -> RecoveryText.examDate(heading.key, schoolYear)?.let { heading to it } }
        if (dates.size !in 1..31 || dates.distinctBy { it.second }.size != dates.size) throw unsupported(Stage.calendarDates)
        for ((heading, date) in dates) {
            val row = sheet.grid.box(heading.cx, heading.cy)
            val glyphs = RecoveryGrid.contentRows(sheet.grid.glyphs(row)).flatten()
            // A note or a second date in the date cell must not disappear.
            if (RecoveryText.examDate(RecoveryText.key(RecoveryText.joined(glyphs)), schoolYear) != date) throw ambiguous(Stage.calendarDates)
            val id = add(sheet, glyphs)
            val day = date.iso8601
            sheet.vertical += RecoverySheet.Axis(day, listOf(id), sheet.left(RecoveryStructure.bounds(glyphs)), heading.cy, row)
            dayEvidence.getOrPut(day) { mutableListOf() } += id
        }
        val rows = sheet.vertical.sortedBy { it.position }.map { it.row!! }
        if (!examRowsReachBoundaries(page, sheet.periods, rows)) throw ambiguous(Stage.calendarDates)
    }

    private fun readWeekDays(sheet: RecoverySheet) {
        val page = sheet.page
        val headerY = sheet.headerY
        val isReturn = kind == RecoveryDocumentKind.`return`
        val bandTop = headerY - page.height / 8
        val candidates = headings(page.glyphs.filter { it.cy < headerY - 2 && (isReturn || it.cy > bandTop) })
            .mapNotNull { heading ->
                val day = if (isReturn) RecoveryText.returnDate(heading.key, year!!)?.iso8601 else weekday(heading.key)
                day?.let { heading to it }
            }.sortedBy { it.first.box.x }
        val labels = if (isReturn) returnDateHeadings(candidates, bandTop) { it.first.cy } else candidates
        if (labels.size != 5 || (isReturn && labels.distinctBy { it.second }.size != 5)) throw unsupported(Stage.calendarDates)
        val edges = if (isReturn) returnDayEdges(sheet.tableGrid, sheet.periods, labels.first().first.cy) else null
        for ((heading, day) in labels) {
            val id = add(sheet, heading.glyphs)
            sheet.horizontal += RecoverySheet.Axis(day, listOf(id), sheet.above(headingBand(sheet, heading, edges)), heading.cx)
            dayEvidence.getOrPut(day) { mutableListOf() } += id
        }
    }

    private fun readWeeklyTable(sheet: RecoverySheet) {
        val gradeIds = mutableMapOf<RecoveryBox, String>()
        val grid = sheet.tableGrid
        val texts = linkedMapOf<PDFBox, String>()
        val (claims, _) = PDF239WeeklyGeometry.read(grid, sheet.periods, check, label = { classBox, row, y ->
            val gradeBox = sheet.grid.box(classBox.left - 2, y)
            val axis = classAxis(sheet, classBox, row, gradeBox, sheet.grid.glyphs(gradeBox), gradeIds, null)
            sheet.vertical += axis
            axis.value
        }) { box, _, _, _ ->
            work.charge()
            val text = texts.getOrPut(box) {
                if (texts.size >= 10_000) throw overLimit()
                sheet.grid.timetableText(sheet.grid.glyphs(box)).joinToString("\n")
            }
            PDF239WeeklyGeometry.Content(text, Unit)
        }
        cellReader.readWeekly(sheet, claims, texts.keys.toList())
    }

    private fun readReturnClasses(sheet: RecoverySheet): Double? {
        val page = sheet.page
        val headerY = sheet.headerY
        val periods = sheet.periods
        val step = periods[1].cx - periods[0].cx
        if (step <= 5) throw ambiguous()
        val first = PDFBox(periods[0].cx - step / 2, 0.0, periods[0].cx + step / 2, headerY + 2)
        val classBox = returnClassBox(sheet, first.left - 2, first.bottom)
        val bottom = page.lines.filter { it.vertical && abs(it.x1 - classBox.right) < 0.3 }.maxOfOrNull { it.y2 } ?: throw unsupported()
        val rows = RecoveryGrid.rows(
            page.glyphs.filter { classBox.left < it.cx && it.cx < classBox.right && it.cy > first.bottom && it.cy < bottom },
        )
        val grades = headings(page.glyphs.filter { it.cx < classBox.left && it.cy > headerY && it.cy < bottom })
            .filter { grade.matches(it.key) }.sortedBy { it.box.y }
        val gradeIds = mutableMapOf<RecoveryBox, String>()
        if (rows.isEmpty()) throw unsupported(Stage.classLabel)
        val owners = rows.map { gradeCell(sheet, classBox, middle(it), grades, rows) }
        fun run(glyphs: List<PDFGlyph>): PDF239SpecialScheduleParser.Run {
            if (glyphs.isEmpty()) throw ambiguous(Stage.classLabel)
            return PDF239SpecialScheduleParser.Run(RecoveryText.joined(glyphs), glyphs.bounds())
        }
        val labels = rows.map(::run)
        val classRows = returnClassRows(page, sheet.tableGrid, labels, periods, owners.map { run(it.second) })
        val band = PDF239SpecialScheduleParser.returnContentBand(sheet.tableGrid, labels.first(), classRows.first(), periods, check)
        for ((index, row) in rows.withIndex()) {
            val (gradeBox, gradeGlyphs) = owners[index]
            val own = classRows[index]
            val classRow = if (index == 0) own.copy(top = band.top) else own
            sheet.vertical += classAxis(sheet, classBox, row, gradeBox, gradeGlyphs, gradeIds, classRow)
        }
        return band.top.takeIf { band.headings.isNotEmpty() }
    }

    private fun classAxis(
        sheet: RecoverySheet, classBox: PDFBox, row: List<PDFGlyph>, gradeBox: PDFBox, gradeGlyphs: List<PDFGlyph>,
        gradeIds: MutableMap<RecoveryBox, String>, classRow: PDFBox?,
    ): RecoverySheet.Axis {
        val name = RecoveryText.key(RecoveryText.joined(gradeGlyphs)) + "_" + RecoveryText.key(RecoveryText.joined(row))
        if (name !in RecoveryValidator.knownClasses) throw ambiguous(Stage.classLabel)
        // One printed grade can belong to several rows, but it is claimed only once.
        val gradeId = gradeIds.getOrPut(RecoveryStructure.bounds(gradeGlyphs)) { add(sheet, gradeGlyphs) }
        val ids = listOf(gradeId, add(sheet, row))
        val region = sheet.left(recoveryBox(gradeBox.copy(right = classBox.right)))
        classEvidence.getOrPut(name) { mutableListOf() } += ids
        return RecoverySheet.Axis(name, ids, region, middle(row), classRow)
    }

    private fun gradeCell(
        sheet: RecoverySheet, classBox: PDFBox, y: Double, grades: List<Heading>, rows: List<List<PDFGlyph>>,
    ): Pair<PDFBox, List<PDFGlyph>> {
        val ruled = try {
            sheet.grid.box(classBox.left - 2, y)
        } catch (error: PDFParseError) {
            if (error.code != Code.unsupported) throw error
            null
        }
        if (ruled != null) {
            val glyphs = sheet.grid.glyphs(ruled)
            if (kind != RecoveryDocumentKind.`return` || glyphs.isNotEmpty()) return ruled to glyphs
        }
        return inferGrade(sheet, grades, rows, y, classBox.left)
    }

    /**
     * A return table may not rule its grades. Rows go to the nearest grade only when every grade then has its exact
     * number of classes.
     */
    private fun inferGrade(
        sheet: RecoverySheet, grades: List<Heading>, rows: List<List<PDFGlyph>>, y: Double, right: Double,
    ): Pair<PDFBox, List<PDFGlyph>> {
        fun members(grade: Heading) = if (grade.key == "AI") 2 else 3
        val expected = kind == RecoveryDocumentKind.`return` && grades.isNotEmpty() && rows.size == grades.sumOf(::members)
        if (!expected) throw unsupported(Stage.gradeLabel)
        fun nearest(cy: Double) = grades.minBy { abs(it.cy - cy) }
        val grade = nearest(y)
        val group = rows.filter { nearest(middle(it)) === grade }.map { sheet.grid.box(it[0].cx, middle(it)) }
        val top = group.minOf { it.top }
        val bottom = group.maxOf { it.bottom }
        if (group.size != members(grade) || grade.box.y < top || grade.box.bottom > bottom) throw ambiguous(Stage.gradeLabel)
        return PDFBox(0.0, top, right, bottom) to grade.glyphs
    }

    /** The first closed class cell below the period heading; a fixed distance could land in the unruled gap. */
    private fun returnClassBox(sheet: RecoverySheet, x: Double, below: Double): PDFBox {
        val lines = sheet.page.lines
        work.charge(lines.size * 5)
        val edges = lines.filter { it.horizontal && it.x1 <= x && x <= it.x2 && it.y1 >= below }.map { it.y1 }.distinct().sorted().take(2)
        if (edges.size != 2) throw unsupported(Stage.gridCell)
        val (top, bottom) = edges
        val box = sheet.grid.box(x, (top + bottom) / 2)
        fun vertical(at: Double) = lines.any { it.vertical && it.x1 == at && it.y1 <= top && it.y2 >= bottom }
        fun horizontal(at: Double) = lines.any { it.horizontal && it.y1 == at && it.x1 <= box.left && it.x2 >= box.right }
        val closed = box.top == top && box.bottom == bottom && vertical(box.left) && vertical(box.right) &&
            horizontal(top) && horizontal(bottom)
        if (!closed) throw ambiguous(Stage.gridCell)
        return box
    }

    private fun addRuledAxes(sheet: RecoverySheet, ruled: RuledHeaders) {
        val day = add(sheet, ruled.day.glyphs)
        sheet.horizontal += RecoverySheet.Axis(ruled.weekday, listOf(day), sheet.above(recoveryBox(ruled.dayBand)), ruled.day.cx)
        dayEvidence.getOrPut(ruled.weekday) { mutableListOf() } += day
        for (entry in ruled.classes) {
            val id = add(sheet, entry.heading.glyphs)
            val middle = (entry.row.top + entry.row.bottom) / 2
            sheet.vertical += RecoverySheet.Axis(entry.value, listOf(id), sheet.left(recoveryBox(entry.row)), middle, entry.row)
            classEvidence.getOrPut(entry.value) { mutableListOf() } += id
        }
    }

    /** One weekday in one closed table. Fonts, sizes and expected lessons never identify the table. */
    private fun readRuledHeaders(sheet: RecoverySheet): RuledHeaders {
        val page = sheet.page
        val lines = page.lines
        work.charge(page.glyphs.sumOf { RecoveryText.bytes(it.text) + 1 } + lines.size)
        fun closed(box: PDFBox): Boolean {
            work.charge(lines.size * 4)
            return listOf(box.top, box.bottom).all { y ->
                lines.any { it.horizontal && abs(it.y1 - y) < 0.3 && it.x1 <= box.left + 0.3 && it.x2 >= box.right - 0.3 }
            } && listOf(box.left, box.right).all { x ->
                lines.any { it.vertical && abs(it.x1 - x) < 0.3 && it.y1 <= box.top + 0.3 && it.y2 >= box.bottom - 0.3 }
            }
        }

        val periods = RecoveryGrid.rows(page.glyphs).filter { it.size == 8 && RecoveryText.joined(it) == "12345678" }
            .singleOrNull() ?: throw unsupported(Stage.periodHeading)
        val heads = periods.map { sheet.grid.box(it.cx, it.cy) }
        val validHeads = heads.toSet().size == 8 && heads.withIndex().all { (index, head) ->
            closed(head) && recoveryBox(head).contains(RecoveryStructure.bounds(listOf(periods[index]))) &&
                head.top == heads[0].top && head.bottom == heads[0].bottom &&
                (index == 0 || abs(heads[index - 1].right - head.left) < 0.3)
        }
        if (!validHeads) throw ambiguous(Stage.periodHeading)

        val (day, weekday) = headings(page.glyphs.filter { it.cy < heads[0].top })
            .mapNotNull { heading -> weekday(heading.key)?.let { heading to it } }.singleOrNull() ?: throw ambiguous(Stage.calendarDates)
        val band = sheet.grid.box(day.cx, day.cy)
        val overAllPeriods = band.bottom <= heads[0].top && abs(band.left - heads[0].left) < 0.3 && abs(band.right - heads[7].right) < 0.3
        if (!closed(band) || !recoveryBox(band).contains(day.box) || !overAllPeriods) throw ambiguous(Stage.calendarDates)

        val classes = mutableListOf<RuledClass>()
        for (heading in headings(page.glyphs.filter { it.cx < heads[0].left && it.cy > heads[0].bottom })) {
            val value = heading.key.replace('-', '_')
            if (value !in RecoveryValidator.knownClasses) continue
            val row = sheet.grid.box(heading.cx, heading.cy)
            work.charge(classes.size + 1)
            val valid = closed(row) && recoveryBox(row).contains(heading.box) && row.right <= heads[0].left &&
                classes.none { it.value == value || it.row == row }
            if (!valid) throw ambiguous(Stage.classLabel)
            for (head in heads) {
                val body = sheet.grid.box((head.left + head.right) / 2, (row.top + row.bottom) / 2)
                if (!closed(body) || body != PDFBox(head.left, row.top, head.right, row.bottom)) throw ambiguous(Stage.gridCell)
            }
            classes += RuledClass(heading, value, row)
        }
        if (classes.isEmpty()) throw unsupported(Stage.classLabel)
        work.charge(lines.size + classes.size * classes.size)
        // Every ruled row needs its own known class: an unknown one must not end up among the notes.
        val edges = lines.filter {
            it.horizontal && it.x1 <= heads[0].left + 0.3 && it.x2 >= heads[7].right - 0.3 && it.y1 >= heads[0].bottom - 0.3
        }.map { it.y1 }.distinct().sorted()
        val rows = classes.map { it.row }.sortedBy { it.top }
        val everyRowKnown = edges.size == rows.size + 1 && edges[0] == heads[0].bottom &&
            rows.withIndex().all { (index, row) -> row.top == edges[index] && row.bottom == edges[index + 1] }
        if (!everyRowKnown) throw ambiguous(Stage.classLabel)
        return RuledHeaders(periods, day, weekday, band, classes)
    }

    private fun readAnnotations(sheet: RecoverySheet) {
        val own = cells.filter { it.page == sheet.number }
        if (own.isEmpty()) throw unsupported()
        val table = boundingBox(own.map { it.box })
        for (row in RecoveryGrid.rows(sheet.remaining)) {
            val box = RecoveryStructure.bounds(row)
            if (box.right > table.x && box.x < table.right && box.bottom > table.y && box.y < table.bottom) throw ambiguous(Stage.gridCell)
            annotations += RecoveryAnnotation(sheet.number, box, listOf(add(sheet, row)), table)
        }
        if (kind == RecoveryDocumentKind.timetable) return
        // Text claimed as a clock or note that nothing uses is still listed as a note.
        val known = buildSet {
            for (evidence in listOf(dayEvidence, classEvidence, clocks.clockEvidence, periodEvidence)) evidence.values.forEach { addAll(it) }
            (clocks.bindings.values + clocks.replicas.values.flatten()).forEach { addAll(it.periodHeaderIds) }
            annotations.forEach { addAll(it.sourceIds) }
            addAll(clocks.commonEvidence)
            addAll(yearEvidence)
            addAll(termEvidence)
        }
        for (source in sources.filter { it.page == sheet.number && it.cellId.isEmpty() && it.id !in known }) {
            annotations += RecoveryAnnotation(sheet.number, source.box, listOf(source.id), table)
        }
    }
}
