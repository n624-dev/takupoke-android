package jp.n624.takupoke.core.special

import java.time.Instant
import java.time.LocalDate
import jp.n624.takupoke.core.common.SchoolDate
import jp.n624.takupoke.core.pdf.PDF239Grid
import jp.n624.takupoke.core.pdf.PDF239SchoolParser
import jp.n624.takupoke.core.pdf.RoomLegend
import jp.n624.takupoke.core.pdf.PDFBox
import jp.n624.takupoke.core.pdf.PDFGlyph
import jp.n624.takupoke.core.pdf.PDFPageLayout
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.pdf.PDFParseError.Branch
import jp.n624.takupoke.core.pdf.PDFParseError.Code
import jp.n624.takupoke.core.pdf.PDFParseError.Stage
import jp.n624.takupoke.core.pdf.bounds
import jp.n624.takupoke.core.pdf.text

/**
 * Reads the exam and exam-return tables. The scope of an exam comes from its
 * headers and ruled rows. A changed layout fails validation and never replaces
 * the previous successful result.
 */
object PDF239SpecialScheduleParser {
    /** Text drawn without a gap, normalized by [PDF239SchoolParser.key]. */
    data class Run(val text: String, val box: PDFBox) {
        val cx: Double get() = (box.left + box.right) / 2
        val cy: Double get() = (box.top + box.bottom) / 2
    }

    data class ParsedPage(
        val dates: List<String>,
        val classes: List<String>,
        val lessons: List<SpecialScheduleLesson>,
        val fullScopeProven: Boolean,
    )

    data class Times(val single: Map<Int, String>, val consecutive: Map<String, String>)

    fun parse(
        pages: List<PDFPageLayout>,
        kind: SpecialScheduleKind,
        digest: String,
        name: String,
        geometry: PDFReturnGeometryRecorder? = null,
        check: () -> Unit = {},
    ): SpecialScheduleAnalysis {
        val exam = kind == SpecialScheduleKind.exam
        if (pages.isEmpty() || pages.size > 12 || (!exam && pages.size != 1)) {
            throw PDFParseError(Code.unsupported, stage = Stage.documentHeading, branch = Branch.b396)
        }
        var year: Int? = null
        var periodTimes: Times? = null
        var dedicatedTimeDate: String? = null
        var fullScopeProven = true
        val lessons = mutableListOf<SpecialScheduleLesson>()
        val scopes = mutableListOf<SpecialScheduleScope>()
        val marks = mutableListOf<List<PDFGlyph>>()
        val notes = mutableListOf<List<PDFGlyph>>()
        for ((index, page) in pages.withIndex()) {
            check()
            val number = index + 1
            marks += requireLimits(page, number)
            val pageYear = schoolYear(page, kind, number)
            if (year != null && year != pageYear) {
                throw PDFParseError(Code.ambiguous, page = number, stage = Stage.yearHeading, branch = Branch.b393)
            }
            year = pageYear
            if (exam) validateDeclaredExamPages(page, count = pages.size, pageNumber = number)
            val rows = PDF239Grid.rows(page.glyphs)
            // The room notes of an exam have no star.
            if (exam) notes += rows.filter(RoomLegend::isUnstarredNote)
            val remarks = if (exam) ExamRoomNotes.read(page, rows) else null
            val pageTimes = readPeriodTimes(page, count = kind.periodCount, pageNumber = number, rows = rows)
            if (periodTimes != null && periodTimes != pageTimes) {
                throw PDFParseError(Code.ambiguous, page = number, stage = Stage.periodHeading, branch = Branch.b392)
            }
            periodTimes = pageTimes
            val parsed = if (exam) {
                parseExamPage(page.withSpecialScheduleRules(), pageYear, number, pageTimes, check)
            } else {
                parseReturnPage(page.withSpecialScheduleRules(), pageYear, pageTimes, geometry, check)
            }
            // The first printed column, before the dates are sorted.
            if (!exam) dedicatedTimeDate = parsed.dates.first()
            scopes += SpecialScheduleScope(page = number, classes = parsed.classes, dates = parsed.dates.sorted())
            fullScopeProven = fullScopeProven && parsed.fullScopeProven
            lessons += parsed.lessons.map {
                if (remarks == null || it.cellRoom.isNotEmpty()) it else it.copy(noteRoom = remarks.room(it.date, it.subject))
            }
            if (lessons.size > PDF239SchoolParser.maximumRecords) throw PDFParseError(Code.limit, branch = Branch.b389)
        }
        val coveredClasses = scopes.flatMap { it.classes }.distinct().sorted()
        if (year == null || periodTimes == null || lessons.isEmpty() || (!exam && coveredClasses.size != 17)) {
            throw PDFParseError(Code.unsupported, branch = Branch.b388)
        }
        val slotCount = SpecialScheduleAnalysis.strictSlotCount(scopes, kind.periodCount)
        val analysis = SpecialScheduleAnalysis(
            kind = kind, sourceDigest = digest, sourceName = name, parsedAt = Instant.now(), schoolYear = year,
            coveredDates = scopes.flatMap { it.dates }.distinct().sorted(), coveredClasses = coveredClasses,
            periodTimes = periodTimes.single,
            lessons = lessons.sortedWith(compareBy<SpecialScheduleLesson>({ it.date }, { it.className }, { it.period }, { it.page })),
            dedicatedTimeDate = dedicatedTimeDate, scopes = scopes,
            strictComparisonCoverage = true.takeIf { fullScopeProven && slotCount <= PDF239SchoolParser.maximumRecords },
            consecutiveTimes = periodTimes.consecutive,
            legend = RoomLegend.read(pages, check, marks, notes),
        )
        if (!analysis.validScopes) {
            throw PDFParseError(Code.ambiguous, stage = Stage.duplicateClass, branch = Branch.b427)
        }
        return analysis
    }

    /** The stars that begin a note are collected on the same pass. */
    private fun requireLimits(page: PDFPageLayout, pageNumber: Int): List<PDFGlyph> {
        val marks = mutableListOf<PDFGlyph>()
        val valid = page.width > 0 && page.height > 0 && page.width <= 5000 && page.height <= 5000 &&
            page.glyphs.size <= 100_000 && page.lines.size <= 100_000 &&
            page.glyphs.all {
                if (RoomLegend.isMark(it)) marks += it
                it.x.isFinite() && it.y.isFinite() && it.width.isFinite() && it.height.isFinite() &&
                    it.text.toByteArray().size <= 64
            }
        if (!valid) throw PDFParseError(Code.limit, page = pageNumber, branch = Branch.b395)
        return marks
    }

    private fun schoolYear(page: PDFPageLayout, kind: SpecialScheduleKind, pageNumber: Int): Int {
        val top = PDF239Grid.rows(page.glyphs.filter { it.cy < page.height / 4 })
        val header = PDF239SchoolParser.key(top.flatten().text())
        val era = eraPattern.find(header)?.groupValues?.get(1)?.toInt()
        val matchesKind = "試験" in header && ("返却" in header) == (kind == SpecialScheduleKind.examReturn)
        if (era == null || era !in 1..99 || !matchesKind) {
            throw PDFParseError(
                Code.unsupported, page = pageNumber, stage = Stage.documentHeading, branch = Branch.b394,
            )
        }
        return 2018 + era
    }

    fun validateDeclaredExamPages(page: PDFPageLayout, count: Int, pageNumber: Int) {
        val rows = PDF239Grid.rows(page.glyphs.filter { it.cy < page.height / 4 || it.cy > page.height * 0.9 })
        for (row in rows) {
            val text = PDF239SchoolParser.key(row.text())
            if (declaredPagesPattern.findAll(text).any { it.groupValues[1].toInt() != count }) {
                throw PDFParseError(
                    Code.ambiguous, page = pageNumber, stage = Stage.documentHeading, branch = Branch.b434,
                )
            }
        }
    }

    fun runs(glyphs: List<PDFGlyph>): List<Run> = PDF239Grid.rows(glyphs).flatMap { row ->
        val chunks = mutableListOf<MutableList<PDFGlyph>>()
        for (glyph in row) {
            val last = chunks.lastOrNull()?.last()
            val separate = last == null ||
                glyph.x - (last.x + last.width) > maxOf(2.0, minOf(last.height, glyph.height) * 0.55)
            if (separate) chunks.add(mutableListOf(glyph)) else chunks.last().add(glyph)
        }
        chunks.map { Run(PDF239SchoolParser.key(it.text()), it.bounds()) }.filter { it.text.isNotEmpty() }
    }

    /** The only row that consists of [sequence] repeated once per class or day. */
    fun periodHeader(page: PDFPageLayout, sequence: String, repeats: Int? = null): List<PDFGlyph> {
        val matching = PDF239Grid.rows(page.glyphs).filter { row ->
            val text = PDF239SchoolParser.key(row.text())
            val count = repeats ?: (text.length / sequence.length)
            count in 1..64 && text == sequence.repeat(count)
        }
        val header = matching.singleOrNull()
        if (header == null || header.size != sequence.length * (repeats ?: (header.size / sequence.length))) {
            throw PDFParseError(Code.unsupported, stage = Stage.periodHeading, branch = Branch.b387)
        }
        return header
    }

    /** A whole label with one date. A printed weekday must agree with that date. */
    fun date(text: String, schoolYear: Int, slash: Boolean): LocalDate? {
        val match = (if (slash) slashDatePattern else examDatePattern).matchEntire(text) ?: return null
        val month = match.groupValues[1].toInt()
        val day = match.groupValues[2].toInt()
        val date = SchoolDate(if (month >= 4) schoolYear else schoolYear + 1, month, day) ?: return null
        val printed = match.groupValues.drop(3).firstOrNull { it.isNotEmpty() }
        return date.takeIf { printed == null || printed == examWeekday(date) }
    }

    fun examWeekday(date: LocalDate): String = "月火水木金土日"[date.dayOfWeek.value - 1].toString()

    /** Zero or one lesson, for one [period] of one ruled [box]. */
    fun lessons(
        grid: PDF239Grid,
        box: PDFBox,
        date: LocalDate,
        className: String,
        period: Int,
        periodXs: List<Double>,
        times: Times,
        pageNumber: Int,
        contentTop: Double? = null,
        geometry: PDFReturnGeometryRecorder? = null,
        dayIndex: Int = 0,
    ): List<SpecialScheduleLesson> {
        val content = PDFBox(
            left = box.left, top = maxOf(box.top, contentTop ?: box.top), right = box.right, bottom = box.bottom,
        )
        val adoptedRows = grid.timetableRows(content).filter { it.text().isNotBlank() }
        geometry?.record(box, content, adoptedRows, day = dayIndex, period = period)
        val lines = adoptedRows.map { it.text().trim() }
        if (lines.size > 8 || lines.sumOf { it.toByteArray().size } > 4096) {
            throw PDFParseError(Code.ambiguous, page = pageNumber, stage = Stage.lessonLines, branch = Branch.b386)
        }
        if (lines.isEmpty()) return emptyList()
        val covered = periodXs.indices.filter { box.left + 0.5 < periodXs[it] && periodXs[it] < box.right - 0.5 }
            .map { it + 1 }
        if (period !in covered) {
            throw PDFParseError(Code.ambiguous, page = pageNumber, stage = Stage.gridCell, branch = Branch.b385)
        }
        val lesson = SpecialScheduleLesson(
            date = date.toString(), className = className, period = period,
            spanStart = covered.first(), spanEnd = covered.last(),
            timeRange = clock(times, covered.first(), covered.last()), lines = lines, page = pageNumber,
        )
        return listOf(lesson)
    }

    private fun clock(times: Times, first: Int, last: Int): String? {
        if (first == last) return times.single[first]
        times.consecutive["$first-$last"]?.let { return it }
        val start = times.single[first]?.substringBefore("〜") ?: return null
        val end = times.single[last]?.substringAfterLast("〜") ?: return null
        return "$start〜$end"
    }

    private const val WEEKDAY = "([月火水木金土日])(?:曜日?)?"
    private val eraPattern = Regex("令和([0-9]{1,2})年度")
    private val declaredPagesPattern = Regex("全([0-9]{1,2})ページ")
    private val slashDatePattern = Regex("([0-9]{1,2})/([0-9]{1,2})")
    private val examDatePattern = Regex("([0-9]{1,2})月([0-9]{1,2})日(?:\\($WEEKDAY\\)|$WEEKDAY)?")
}
