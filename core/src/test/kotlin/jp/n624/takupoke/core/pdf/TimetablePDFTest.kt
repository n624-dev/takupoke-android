package jp.n624.takupoke.core.pdf

import java.time.LocalDate
import jp.n624.takupoke.core.home.HomeSchedule
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.pdf.PDFParseError.Branch
import jp.n624.takupoke.core.pdf.PDFParseError.Code
import jp.n624.takupoke.core.pdf.PDFParseError.Stage
import jp.n624.takupoke.core.recovery.RecoveryManualComparison
import jp.n624.takupoke.core.special.TimetableLessonNames
import jp.n624.takupoke.core.timetable.TimetableDaySchedule
import jp.n624.takupoke.core.timetable.TimetablePresentation
import jp.n624.takupoke.core.timetable.TimetableSchedule
import jp.n624.takupoke.core.timetable.lessonSelection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory

private fun text(value: String, x: Double, y: Double, step: Double = 4.0) = value.mapIndexed { index, character ->
    PDFGlyph(character.toString(), x + index * step, y - 3, step, 6.0)
}

private fun h(y: Double) = PDFRule(10.0, y, 1100.0, y)
private fun v(x: Double, top: Double, bottom: Double) = PDFRule(x, top, x, bottom)

/** A made-up timetable with three classes; every cell but a few is empty. */
private fun timetable(): PDFPageLayout {
    val lines = listOf(60.0, 80.0, 100.0, 160.0, 220.0, 280.0).map(::h) +
        listOf(20.0, 50.0, 100.0).map { v(it, 60.0, 280.0) } +
        (0..40).map { v(100 + it * 20.0, 60.0, 80.0) } +
        (0..20).map { v(100 + it * 40.0, 100.0, 280.0) }
    val classes = listOf(Triple("1", "ZZ", 130.0), Triple("2", "YY", 190.0), Triple("AI", "3", 250.0))
    val glyphs = text("令和14年度前期時間割", 200.0, 20.0) +
        (0 until 40).flatMap { text("${it % 8 + 1}", 108 + it * 20.0, 70.0) } +
        classes.flatMap { (grade, label, y) -> text(grade, 30.0, y) + text(label, 70.0, y) } +
        text("架空科目Q", 104.0, 112.0) + text("架空教員Q", 104.0, 130.0) + text("架空室Q", 104.0, 148.0) +
        text("架空X・架空Y", 104.0, 172.0) + text("教員X・教員Y", 104.0, 190.0) + text("・架空室Y", 104.0, 208.0) +
        text("架空科目Z", 264.0, 232.0)
    return PDFPageLayout(1100.0, 600.0, glyphs, lines)
}

private fun PDFPageLayout.replacing(top: Double, bottom: Double, glyphs: List<PDFGlyph>) =
    copy(glyphs = this.glyphs.filterNot { it.x >= 100 && it.x < 140 && it.cy > top && it.cy < bottom } + glyphs)

private fun parallelFields(fields: List<String>) =
    timetable().replacing(160.0, 220.0, fields.flatMapIndexed { index, value -> text(value, 104.0, 172 + index * 18.0, 2.0) })

private fun parse(page: PDFPageLayout, check: () -> Unit = {}) =
    PDFSchoolParser.parse(listOf(page), MaterialKind.timetable, "synthetic-digest", "synthetic.pdf", check)

private fun PDFAnalysis.lesson(className: String) = lessons.first { it.className == className }

@Serializable
private data class ReferencePage(val width: Double, val height: Double, val glyphs: List<PDFGlyph>, val lines: List<PDFRule>)

class TimetablePDFTest {
    @Test
    fun notesAreSavedWithoutChangingTheLessonsOrProvenBlanks() {
        val page = timetable()
        val plain = parse(page)
        fun withNote(note: String) = parse(page.copy(glyphs = page.glyphs + text(note, 20.0, 500.0)))
        val result = withNote("＊ 架空室Q：架空演習室（架空棟2階）")
        assertEquals(plain.lessons, result.lessons)
        assertEquals(plain.strictTimetableSlots, result.strictTimetableSlots)
        assertEquals("架空演習室（架空棟2階）", result.legend?.rooms?.single()?.fullName)
        val json = jp.n624.takupoke.core.common.storageJson
        fun reopen(value: PDFAnalysis) = json.decodeFromString(PDFAnalysis.serializer(), json.encodeToString(PDFAnalysis.serializer(), value))
        assertEquals(result, reopen(result))
        assertNull(reopen(plain.copy(version = 38)).legend)
        assertTrue(PDFAnalysis.currentVersion(MaterialKind.timetable) > 38)
        assertEquals(4, PDFAnalysis.currentVersion(MaterialKind.events))
        val damaged = withNote("* 架空室Q：" + "架".repeat(81))
        assertNull(damaged.legend)
        assertEquals(plain.lessons, damaged.lessons)
    }

    @Test
    fun invalidPageScopeAndTableLabelsHaveDistinctDiagnostics() {
        val base = timetable()
        fun reject(pages: List<PDFPageLayout>, expected: PDFParseError) {
            val error = assertFailsWith<PDFParseError> { PDFSchoolParser.parse(pages, MaterialKind.timetable, "made-up", "table.pdf") }
            assertEquals(expected, error)
        }
        for (count in listOf(0, 13)) reject(List(count) { base }, PDFParseError(Code.unsupported, branch = Branch.b369))
        reject(List(2) { base }, PDFParseError(Code.unsupported, 1, Stage.documentHeading, branch = Branch.b365))
        for (invalid in listOf(
            base.copy(width = 5000.1), base.copy(height = 0.0), base.copy(glyphs = emptyList()),
            base.copy(glyphs = base.glyphs + base.glyphs.first().copy(text = "A".repeat(65))),
            base.copy(lines = base.lines + h(Double.NaN)), base.copy(arrows = listOf(PDFArrow(123.0, 42.0, 42.0))),
        )) reject(listOf(base, invalid), PDFParseError(Code.limit, 2, branch = Branch.b368))
        fun omit(predicate: (PDFGlyph) -> Boolean) = base.copy(glyphs = base.glyphs.filterNot(predicate))
        reject(listOf(omit { it.cy == 20.0 }), PDFParseError(Code.unsupported, 1, Stage.yearHeading, branch = Branch.b367))
        reject(listOf(omit { it.cy == 70.0 }), PDFParseError(Code.unsupported, 1, Stage.periodHeading, branch = Branch.b380))
        reject(listOf(omit { it.cy > 100 && it.x >= 100 }), PDFParseError(Code.unsupported, 1, branch = Branch.b370))
        reject(listOf(omit { it.x == 30.0 && it.cy == 130.0 }), PDFParseError(Code.ambiguous, 1, Stage.gradeLabel, branch = Branch.b377))
        val damaged = base.copy(glyphs = base.glyphs + text("?", 80.0, 130.0))
        reject(listOf(damaged), PDFParseError(Code.ambiguous, 1, Stage.classLabel, branch = Branch.b378))
        val duplicate = base.copy(glyphs = base.glyphs.map {
            if (it.cy == 190.0 && it.x < 100) it.copy(text = if (it.x < 50) "1" else "Z") else it
        })
        reject(listOf(duplicate), PDFParseError(Code.ambiguous, 1, Stage.duplicateClass, branch = Branch.b376))
        val accepted = parse(base.copy(width = 5000.0))
        assertEquals(8, accepted.lessons.size)
        assertEquals(parse(base).lessons, accepted.lessons)
    }

    @Test
    fun everyOccupiedPeriodCountsTowardTheTimetableLimit() {
        fun label(index: Int) = "${'K' + index / 26}${'A' + index % 26}"
        fun page(rows: Int): PDFPageLayout {
            val base = timetable()
            val bottom = 100.0 + rows * 16
            val glyphs = base.glyphs.filter { it.cy < 100 } + (0 until rows).flatMap { index ->
                val y = 108.0 + index * 16
                text("2", 30.0, y) + text(label(index), 70.0, y) + text("Q", 104.0, y)
            }
            val lines = base.lines.filter { it.y2 <= 80 } +
                listOf(20.0, 50.0, 100.0, 900.0).map { v(it, 60.0, bottom) } +
                (0..rows).map { h(100.0 + it * 16) }
            return base.copy(height = bottom + 10, glyphs = glyphs, lines = lines)
        }
        val result = parse(page(250))
        assertEquals(10_000, result.lessons.size)
        assertEquals((0 until 250).flatMap { index ->
            (1..5).flatMap { day ->
                (1..8).map { period -> PDFLesson("2_${label(index)}", day, period, TimetableLessonNames("Q", "", ""), "Q", 1) }
            }
        }, result.lessons)
        assertEquals(PDFParseError(Code.limit, branch = Branch.b371, page = 1), assertFailsWith<PDFParseError> { parse(page(251)) })
    }

    @Test
    fun damagedParallelCellReportsTheFirstAffectedPeriodAndLineCount() {
        fun reject(input: PDFPageLayout, lines: Int, stage: Stage, branch: Branch) {
            val error = assertFailsWith<PDFParseError> { parse(input) }
            assertEquals(PDFParseError(Code.ambiguous, 1, stage, PDFParseError.Cell(2, 1, 1, lines), branch = branch), error)
        }
        reject(parallelFields(listOf("架空X・架空Y", "教員X・教員Y", "室X")), 3, Stage.parallelLessons, Branch.b373)
        for (subject in listOf("・架空Y", "架空X・")) {
            reject(parallelFields(listOf(subject, "教員X・教員Y", "室X・室Y")), 3, Stage.emptySubject, Branch.b372)
        }
        val four = (0..3).flatMap { text("項目$it", 104.0, 167.0 + it * 14) }
        reject(timetable().replacing(160.0, 220.0, four), 4, Stage.lessonLines, Branch.b374)
        val good = parse(parallelFields(listOf("架空X・架空Y", "教員X・教員Y", "・架空室Y")))
        assertEquals(parse(timetable()).lessons, good.lessons)
        assertEquals(8, good.lessons.size)
    }

    @Test
    fun readsPeriodsParallelLessonsAndEmptyRooms() {
        val result = parse(timetable())
        assertEquals(PDFAnalysis.parserVersion, result.version)
        assertEquals(2032 to "前期", result.schoolYear to result.term)
        assertEquals(8, result.lessons.size)
        val parallel = result.lessons.filter { it.className == "2_YY" }
        assertEquals(listOf(1, 1, 2, 2), parallel.map { it.period })
        assertEquals(listOf("", "架空室Y", "", "架空室Y"), parallel.map { it.names.room })
        assertEquals(listOf("架空X", "架空Y", "架空X", "架空Y"), parallel.map { it.names.subject })
        assertEquals(listOf(2, 2), result.lessons.filter { it.className == "AI_3" }.map { it.weekday })
    }

    @Test
    fun continuingParallelLessonKeepsEachOriginalCellOnHomeAndTimetable() {
        val day = LocalDate.of(2032, 4, 5)
        val classes = listOf("2_YY")
        val first = listOf("数学・英語", "教員A・教員B", "101・102")
        for (second in listOf(listOf("数学・物理", "教員A・教員C", "101・103"), first)) {
            fun cell(fields: List<String>, x: Double) = fields.flatMapIndexed { i, value -> text(value, x, 172 + i * 18.0, 2.0) }
            val page = timetable().replacing(160.0, 220.0, cell(first, 102.0) + cell(second, 122.0))
            val parsed = parse(page.copy(lines = page.lines + v(120.0, 160.0, 220.0)))
            assertEquals(8, parsed.lessons.size)
            val parallel = parsed.lessons.filter { it.className == classes.single() }
            assertEquals(
                listOf(1 to "数学", 1 to "英語", 2 to "数学", 2 to if (second == first) "英語" else "物理"),
                parallel.map { it.period to it.names.subject },
            )
            val schedule = TimetableDaySchedule(parsed, null, null, emptyList(), includesChanges = true)
            val home = HomeSchedule(TimetablePresentation(schedule, null), day, classes, international = false)
            val blocks = home.groups.single().blocks
            val cards = TimetableSchedule.dayLayout(day, classes, parsed, null, true, null, emptyList(), false).placements.map { it.card }
            val expected = if (second == first) listOf("数学" to 1..2, "英語" to 1..2)
                else listOf("数学" to 1..2, "英語" to 1..1, "物理" to 2..2)
            fun subject(block: TimetableSchedule.GridBlock) = assertIs<TimetableSchedule.GridBlock.Content.Normal>(block.content)
                .lesson.names.subject
            for (shown in listOf(blocks, cards.map { it.block })) {
                val actual = shown.map { subject(it) to it.startPeriod..it.endPeriod }
                assertEquals(expected.sortedBy { it.first }, actual.sortedBy { it.first })
            }
            val block = blocks.single { subject(it) == "数学" }
            val fromHome = assertIs<HomeSchedule.Selection.Lesson>(home.selection(block, classes.single())).selection
            val fromTimetable = cards.single { subject(it.block) == "数学" }.lessonSelection(day)
            val originals = if (first == second) mapOf(first.joinToString("\n") to listOf(1, 2))
                else mapOf(first.joinToString("\n") to listOf(1), second.joinToString("\n") to listOf(2))
            for (detail in listOf(fromHome, fromTimetable)) {
                assertEquals(1 to 2, detail.startPeriod to detail.endPeriod)
                assertEquals(second != first, detail.showsOriginalCells)
                assertEquals(originals, detail.originalCells)
            }
        }
    }

    @Test
    fun matchesTheResultsOfTheIOSParser() {
        val json = Json { ignoreUnknownKeys = true }
        val source = assertNotNull(javaClass.getResource("/ios-parity-pdf.json")).readText()
        val cases = json.decodeFromString<JsonObject>(source).getValue("pdf").jsonArray.map { it as JsonObject }
        assertEquals(9, cases.size)
        for (case in cases) {
            val id = case.getValue("id").jsonPrimitive.content
            val pages = json.decodeFromJsonElement<List<ReferencePage>>(case.getValue("pages"))
                .map { PDFPageLayout(it.width, it.height, it.glyphs, it.lines) }
            val expected = case.getValue("expected") as JsonObject
            fun read() = PDFSchoolParser.parse(pages, MaterialKind.timetable, "digest", "name")
            val error = expected["error"]?.jsonPrimitive?.content
            if (error != null) {
                assertEquals(error, assertFailsWith<PDFParseError>(id) { read() }.stage?.diagnosticCode, id)
                continue
            }
            val result = read()
            assertEquals(expected.getValue("schoolYear").jsonPrimitive.int, result.schoolYear, id)
            assertEquals(expected.getValue("term").jsonPrimitive.content, result.term, id)
            assertEquals(json.decodeFromJsonElement<List<PDFLesson>>(expected.getValue("lessons")), result.lessons, id)
        }
    }

    @Test
    fun comparisonContainsOnlyProvenEmptySlots() {
        val analysis = parse(timetable())
        val previous = assertNotNull(analysis.strictComparisonSnapshot())
        assertEquals(120, previous.scope.slots.size)
        assertTrue(previous.complete)
        val blank = RecoveryManualComparison.Slot("1_ZZ", "1", 3)
        assertEquals(emptyList(), previous.entries[blank])
        assertEquals(2, previous.entries[RecoveryManualComparison.Slot("2_YY", "1", 1)]?.size)
        assertFailsWith<IllegalStateException> { analysis.strictComparisonSnapshot { error("stop") } }

        assertNull(analysis.copy(strictTimetableSlots = analysis.strictTimetableSlots?.dropLast(1)).strictComparisonSnapshot())
        val old = assertNotNull(analysis.copy(strictTimetableSlots = null).strictComparisonSnapshot())
        assertNull(old.entries[blank])
        assertFalse(RecoveryManualComparison.compare(previous, old).available)
    }

    private fun boundaryTable(): PDFPageLayout {
        // Monday 1–2 share a cell. Periods 3 and 4 are separate, with 4 blank in the middle.
        val page = timetable().replacing(
            100.0, 280.0,
            text("AA", 104.0, 130.0) + text("BB", 104.0, 190.0) + text("CC", 104.0, 250.0),
        )
        return page.copy(
            lines = page.lines + v(160.0, 100.0, 280.0),
            glyphs = page.glyphs +
                text("A", 144.0, 130.0) + text("B", 144.0, 190.0) + text("C", 144.0, 250.0) +
                text("X", 164.0, 130.0) + text("Y", 164.0, 250.0) +
                text("U", 264.0, 130.0) + text("V", 264.0, 190.0),
        )
    }

    private fun boundaryLessons(): List<PDFLesson> {
        fun row(name: String, pair: String, third: String, fourth: String?, tuesday: String) = buildList<PDFLesson> {
            fun lesson(day: Int, period: Int, subject: String) =
                PDFLesson(name, day, period, TimetableLessonNames(subject), subject, 1)
            add(lesson(1, 1, pair))
            add(lesson(1, 2, pair))
            add(lesson(1, 3, third))
            if (fourth != null) add(lesson(1, 4, fourth))
            add(lesson(2, 1, tuesday))
            add(lesson(2, 2, tuesday))
        }
        return row("1_ZZ", "AA", "A", "X", "U") + row("2_YY", "BB", "B", null, "V") +
            row("AI_3", "CC", "C", "Y", "架空科目Z")
    }

    private fun PDFPageLayout.shiftBoundary(y: Double, offset: Int, left: Double, right: Double): PDFPageLayout {
        val shifted = y + offset
        return copy(lines = lines.filterNot { it.horizontal && it.y1 == y } + listOf(
            PDFRule(10.0, y, left, y), PDFRule(left, shifted, right, shifted), PDFRule(right, y, 1100.0, y),
        ))
    }

    @Test
    fun alignedClassAndPeriodLinesKeepAllLessonsAndProveTheBlanks() {
        val result = parse(boundaryTable())
        val expected = boundaryLessons()
        val slots = listOf("1_ZZ", "2_YY", "AI_3").flatMap { name ->
            (1..5).flatMap { day -> (1..8).map { period -> PDFTimetableSlot(name, day, period) } }
        }
        assertEquals(expected, result.lessons)
        assertEquals(slots, result.strictTimetableSlots)
        val occupied = expected.map { PDFTimetableSlot(it.className, it.weekday, it.period) }.toSet()
        val blanks = (slots - occupied).map { it.comparisonSlot }.toSet()
        assertEquals(blanks, assertNotNull(result.strictComparisonSnapshot()).entries.filterValues { it.isEmpty() }.keys)
    }

    @Test
    fun aCompleteClassBoundaryStopsLessonsBeforeRuledSummaries() {
        val base = boundaryTable()
        val slots = assertNotNull(parse(base).strictTimetableSlots)
        for (width in listOf(160.0, 20.0)) for (continuous in listOf(true, false)) {
            val edges = (0..(800 / width).toInt()).map { 100 + it * width }
            val lines = base.lines.map {
                if (continuous && it.vertical && it.x1 in edges && it.y2 == 280.0) it.copy(y2 = 320.0) else it
            } + edges.filter { x -> !continuous || base.lines.none { it.vertical && it.x1 == x && it.y2 == 280.0 } }
                .map { v(it, 280.0, 320.0) } + edges.zipWithNext { left, right -> horizontal(left, 320.0, right) }
            val summary = edges.dropLast(1).flatMap { text("計6時間", it + width / 2 + 4, 300.0, 1.0) }
            val result = parse(base.copy(lines = lines, glyphs = base.glyphs + summary))
            assertEquals(boundaryLessons(), result.lessons)
            assertEquals(slots, result.strictTimetableSlots)
        }
    }

    @TestFactory
    fun shiftedPeriodLinesKeepLessonsInTheirOwnClass(): List<DynamicTest> = buildList {
        for (y in listOf(160.0, 220.0)) {
            for (offset in listOf(-11, -8, -3, -2, -1, 1, 2, 3, 8, 11)) {
                for ((columns, right) in listOf("all periods" to 900.0, "Monday 1–4" to 180.0)) {
                    add(DynamicTest.dynamicTest("class $y, $columns at ${y + offset}") {
                        val result = parse(boundaryTable().shiftBoundary(y, offset, 100.0, right))
                        assertNull(result.strictTimetableSlots)
                        assertEquals(boundaryLessons(), result.lessons)
                    })
                }
            }
        }
    }

    @Test
    fun aShiftedLineBesideAShortRowKeepsItsFreePeriod() {
        val page = boundaryTable()
        // The class label and lessons move with the lower line of the middle row.
        for (height in listOf(30, 40)) {
            val short = page.copy(
                lines = page.lines.map { if (it == h(220.0)) h(160.0 + height) else it },
                glyphs = page.glyphs.map { if (it.cy == 190.0) it.copy(y = it.y - 30 + height / 2) else it },
            )
            for (offset in listOf(-11, 11)) {
                val result = parse(short.shiftBoundary(160.0, offset, 100.0, 180.0))
                assertNull(result.strictTimetableSlots)
                assertEquals(boundaryLessons(), result.lessons, "height=$height offset=$offset")
            }
        }
    }

    @TestFactory
    fun textBetweenTheTwoLinesBelongsToItsPrintedCell(): List<DynamicTest> =
        listOf("A" to 8, "B" to -8).map { (subject, offset) ->
            DynamicTest.dynamicTest("Monday 3, $subject at ${160 + offset / 2}") {
                val page = boundaryTable().shiftBoundary(160.0, offset, 140.0, 160.0)
                // Fit the whole glyph between the class line and the period line.
                val moved = page.glyphs.map {
                    if (it.x == 144.0 && it.text == subject) it.copy(y = 160.0 + offset / 2 - it.height / 2) else it
                }
                val result = parse(page.copy(glyphs = moved))
                assertNull(result.strictTimetableSlots)
                assertEquals(boundaryLessons(), result.lessons)
            }
        }

    @TestFactory
    fun shiftedLinesBetweenBlankCellsDoNotProveEmptyPeriods(): List<DynamicTest> = buildList {
        for (y in listOf(160.0, 220.0)) {
            for (offset in listOf(-8, 8)) {
                add(DynamicTest.dynamicTest("class $y, blank Monday 5–6 at ${y + offset}") {
                    val result = parse(boundaryTable().shiftBoundary(y, offset, 180.0, 220.0))
                    val expected = boundaryLessons()
                    assertEquals(expected, result.lessons)
                    assertNull(result.strictTimetableSlots)
                    val snapshot = assertNotNull(result.strictComparisonSnapshot())
                    val occupied = expected.map { RecoveryManualComparison.Slot(it.className, it.weekday.toString(), it.period) }
                    assertEquals(occupied.toSet(), snapshot.entries.keys)
                    assertTrue(snapshot.entries.values.all { it.isNotEmpty() })
                })
            }
        }
    }

    @Test
    fun shortDividerCloserToTheClassLineKeepsTheNarrowLessonInTheSecondClass() {
        val page = boundaryTable()
        val lines = page.lines.filterNot { it.horizontal && it.y1 == 160.0 } + listOf(
            PDFRule(10.0, 160.0, 100.0, 160.0), PDFRule(100.0, 154.0, 220.0, 154.0),
            PDFRule(100.0, 171.0, 260.0, 171.0), PDFRule(260.0, 160.0, 900.0, 160.0),
        )
        val result = parse(page.copy(lines = lines, glyphs = page.glyphs + text("N", 184.0, 162.5)))
        assertMondayPair(result, mondayPair("2_YY", "N"))
    }

    private fun mondayPair(name: String, subject: String) = (5..6).map {
        PDFLesson(name, 1, it, TimetableLessonNames(subject), subject, 1)
    }

    private fun assertMondayPair(result: PDFAnalysis, expected: List<PDFLesson>) {
        assertNull(result.strictTimetableSlots)
        val (pair, rest) = result.lessons.partition { it.weekday == 1 && it.period in 5..6 }
        assertEquals(expected, pair)
        assertEquals(boundaryLessons(), rest)
    }

    @Test
    fun jointLessonBesideAShiftedLineStaysInBothClasses() {
        val original = boundaryTable()
        val page = original.copy(lines = original.lines.map { if (it == h(160.0)) h(140.0) else it })
            .shiftBoundary(140.0, 8, 100.0, 180.0)
        val lines = page.lines.map {
            if (it.horizontal && it.y1 == 140.0 && it.x1 == 180.0) it.copy(x1 = 220.0) else it
        }
        val result = parse(page.copy(lines = lines, glyphs = page.glyphs + text("J", 184.0, 150.0)))
        assertMondayPair(result, mondayPair("1_ZZ", "J") + mondayPair("2_YY", "J"))
    }

    @Test
    fun jointLessonInOnePartOfADividedRowStaysInBothClasses() {
        for ((dividers, y) in listOf(listOf(120.0, 140.0) to 180.0, listOf(180.0, 200.0) to 140.0)) {
            val page = boundaryTable()
            val lines = page.lines.filterNot { it.horizontal && it.y1 == 160.0 } + listOf(
                PDFRule(10.0, 160.0, 180.0, 160.0), PDFRule(220.0, 160.0, 1100.0, 160.0),
            ) + dividers.map { PDFRule(180.0, it, 220.0, it) }
            val result = parse(page.copy(lines = lines, glyphs = page.glyphs + text("J", 184.0, y)))
            assertMondayPair(result, mondayPair("1_ZZ", "J") + mondayPair("2_YY", "J"))
        }
    }

    @Test
    fun jointLessonInAThirdOfARowWithOneOtherLessonStaysInBothClasses() {
        for (bottom in listOf(177.8, 178.0, 178.2, 179.9, 180.0)) {
            val page = boundaryTable()
            val lines = page.lines.filterNot { it.horizontal && it.y1 == 160.0 } + listOf(
                PDFRule(10.0, 160.0, 180.0, 160.0), PDFRule(180.0, bottom, 220.0, bottom), PDFRule(220.0, 160.0, 1100.0, 160.0),
            )
            val glyphs = page.glyphs + text("J", 184.0, 140.0) + text("P", 184.0, 200.0)
            val middle = (mondayPair("2_YY", "J") + mondayPair("2_YY", "P")).sortedBy { it.period }
            assertMondayPair(parse(page.copy(lines = lines, glyphs = glyphs)), mondayPair("1_ZZ", "J") + middle)
        }
    }

    @Test
    fun neighbouringJointLessonsInEqualPartsStayInBothClasses() {
        val page = boundaryTable()
        val lines = page.lines.filterNot { it.horizontal && it.y1 == 160.0 } + listOf(
            PDFRule(10.0, 160.0, 180.0, 160.0), PDFRule(260.0, 160.0, 1100.0, 160.0),
            PDFRule(180.0, 180.0, 260.0, 180.0), PDFRule(180.0, 200.0, 260.0, 200.0),
        )
        val glyphs = page.glyphs + text("J", 184.0, 140.0) + text("K", 224.0, 140.0)
        val lessons = parse(page.copy(lines = lines, glyphs = glyphs)).lessons
        val joint = lessons.filter { it.sourceText in listOf("J", "K") }
            .map { Triple(it.className, it.period, it.sourceText) }.toSet()
        val expected = listOf("1_ZZ", "2_YY").flatMap { name ->
            listOf(5, 6, 7, 8).map { Triple(name, it, if (it < 7) "J" else "K") }
        }.toSet()
        assertEquals(expected, joint)
        assertEquals(boundaryLessons().size + 8, lessons.size)
    }

    @Test
    fun jointLessonsOnBothSidesOfADividedRowKeepTheMiddleClass() {
        val page = boundaryTable()
        val lines = page.lines.filterNot { it.horizontal && it.y1 in listOf(160.0, 220.0) } + listOf(160.0, 220.0).flatMap {
            listOf(PDFRule(10.0, it, 180.0, it), PDFRule(220.0, it, 1100.0, it))
        } + listOf(179.0, 201.0).map { PDFRule(180.0, it, 220.0, it) }
        val glyphs = page.glyphs + text("J", 184.0, 140.0) + text("P", 184.0, 190.0) + text("K", 184.0, 240.0)
        val lessons = parse(page.copy(lines = lines, glyphs = glyphs)).lessons.filter { it.weekday == 1 && it.period in 5..6 }
        for (period in 5..6) {
            val classes = lessons.filter { it.period == period }.groupBy({ it.sourceText }, { it.className }).mapValues { it.value.toSet() }
            assertEquals(mapOf("J" to setOf("1_ZZ", "2_YY"), "P" to setOf("2_YY"), "K" to setOf("2_YY", "AI_3")), classes)
        }
    }

    @Test
    fun jointLessonReachingIntoTheThirdClassStaysInTheFirstTwo() {
        val page = boundaryTable()
        val lines = page.lines.filterNot { it.horizontal && it.y1 in listOf(160.0, 220.0) } + listOf(
            PDFRule(10.0, 160.0, 180.0, 160.0), PDFRule(220.0, 160.0, 1100.0, 160.0),
            PDFRule(10.0, 220.0, 180.0, 220.0), PDFRule(180.0, 228.0, 220.0, 228.0), PDFRule(220.0, 220.0, 1100.0, 220.0),
        )
        val result = parse(page.copy(lines = lines, glyphs = page.glyphs + text("J", 184.0, 164.0)))
        assertMondayPair(result, mondayPair("1_ZZ", "J") + mondayPair("2_YY", "J"))
    }

    @Test
    fun splitLessonsBesideAShiftedLineStayInOneClass() {
        val page = boundaryTable().shiftBoundary(160.0, -8, 100.0, 180.0)
        val result = parse(page.copy(
            lines = page.lines + PDFRule(180.0, 190.0, 220.0, 190.0),
            glyphs = page.glyphs + text("P", 184.0, 175.0) + text("Q", 184.0, 205.0),
        ))
        val split = (mondayPair("2_YY", "P") + mondayPair("2_YY", "Q")).sortedBy { it.period }
        assertMondayPair(result, split)
    }

    @Test
    fun aLineShiftedIntoASplitRowDoesNotAddTheUpperLesson() {
        val page = boundaryTable().shiftBoundary(160.0, 11, 100.0, 220.0)
        val result = parse(page.copy(
            lines = page.lines + PDFRule(180.0, 194.0, 220.0, 194.0),
            glyphs = page.glyphs + text("P", 184.0, 182.0) + text("Q", 184.0, 207.0) + text("R", 184.0, 130.0),
        ))
        val split = (mondayPair("2_YY", "P") + mondayPair("2_YY", "Q")).sortedBy { it.period }
        assertMondayPair(result, mondayPair("1_ZZ", "R") + split)
    }

    @Test
    fun blankSubdivisionsDoNotShortenTheLastClassForOverlapChecks() {
        val page = boundaryTable().shiftBoundary(220.0, 10, 180.0, 220.0)
        val result = parse(page.copy(
            lines = page.lines + PDFRule(180.0, 252.0, 220.0, 252.0),
            glyphs = page.glyphs + text("R", 184.0, 190.0),
        ))
        assertMondayPair(result, mondayPair("2_YY", "R"))
    }

    @Test
    fun notesBelowAShortPeriodStayOutsideTheLastClass() {
        val page = boundaryTable()
        val lines = page.lines.filterNot { it == h(280.0) } + listOf(
            PDFRule(10.0, 280.0, 100.0, 280.0), PDFRule(100.0, 290.0, 180.0, 290.0),
            PDFRule(180.0, 280.0, 220.0, 280.0), PDFRule(220.0, 290.0, 900.0, 290.0),
        )
        val glyphs = page.glyphs + text("L", 224.0, 285.0) + text("NOTE", 184.0, 300.0)
        val expected = (7..8).map { PDFLesson("AI_3", 1, it, TimetableLessonNames("L"), "L", 1) }
        val base = PDFRule(180.0, 320.0, 220.0, 320.0)
        for (notes in listOf(
            emptyList(), listOf(base), listOf(base, v(180.0, 280.0, 320.0), v(220.0, 280.0, 320.0)),
            listOf(base, PDFRule(180.0, 295.0, 220.0, 295.0), v(180.0, 295.0, 320.0), v(220.0, 295.0, 320.0)),
        )) {
            val result = parse(page.copy(lines = lines + notes, glyphs = glyphs))
            val (extra, rest) = result.lessons.partition { it.weekday == 1 && it.period in 7..8 }
            assertEquals(expected, extra)
            assertEquals(boundaryLessons(), rest)
        }
    }

    @Test
    fun aDetachedBoxLevelWithTheClassLabelStaysOutsideTheLastClass() {
        val page = boundaryTable()
        val borders = page.lines.filter { it.vertical && it.x1 in listOf(180.0, 220.0) && it.y1 >= 100.0 }
        for (top in listOf(261.8, 262.0, 264.0, 266.0)) {
            val lines = page.lines - borders.toSet() + borders.map { it.copy(y2 = 260.0) } + listOf(
                PDFRule(180.0, 260.0, 220.0, 260.0), PDFRule(180.0, top, 220.0, top),
                v(180.0, top, 280.0), v(220.0, top, 280.0),
            )
            for (y in listOf(272.0, 273.0)) {
                val glyphs = page.glyphs + text("P", 184.0, 240.0) + text("NOTE", 184.0, y)
                assertMondayPair(parse(page.copy(lines = lines, glyphs = glyphs)), mondayPair("AI_3", "P"))
            }
        }
    }

    @Test
    fun aMergedBlankPartKeepsTheLessonsBelowIt() {
        val page = boundaryTable()
        val borders = page.lines.filter { it.vertical && it.x1 in listOf(180.0, 220.0) && it.y1 >= 100.0 }
        val glyphs = page.glyphs.filterNot { it.text in setOf("C", "Y") } + text("Q", 184.0, 272.0)
        val continuous = page.lines - borders.toSet() + borders.flatMap { listOf(it.copy(y2 = 252.0), it.copy(y1 = 258.0)) } + listOf(
            PDFRule(140.0, 252.0, 260.0, 252.0), PDFRule(140.0, 258.0, 260.0, 258.0),
        )
        val centred = page.glyphs.filterNot { it.text in setOf("C", "Y") } + text("Q", 184.0, 269.0)
        val original = parse(page.copy(lines = continuous, glyphs = centred)).lessons
        assertEquals(mondayPair("AI_3", "Q"), original.filter { it.weekday == 1 && it.className == "AI_3" })
        for (top in listOf(258.0, 264.0)) for (offset in listOf(0.0, 0.75)) {
            val lines = page.lines - borders.toSet() + borders.flatMap { listOf(it.copy(y2 = 252.0), it.copy(y1 = top)) } + listOf(
                PDFRule(140.0, 252.0, 260.0, 252.0), PDFRule(180.0, top, 220.0, top),
                PDFRule(140.0, top + offset, 180.0, top + offset), PDFRule(220.0, top + offset, 260.0, top + offset),
            )
            val lessons = parse(page.copy(lines = lines, glyphs = glyphs)).lessons
            assertEquals(mondayPair("AI_3", "Q"), lessons.filter { it.weekday == 1 && it.className == "AI_3" })
        }
    }

    @Test
    fun aClippedRuleBelowTheHeadingsKeepsAJointLessonInTheFirstClass() {
        val page = boundaryTable()
        for ((left, right) in listOf(100.0 to 900.0, 102.0 to 900.0, 100.0 to 898.0)) {
            val lines = page.lines.filterNot { it.horizontal && it.y1 in listOf(100.0, 160.0) } + listOf(
                PDFRule(left, 100.0, 419.0, 100.0), PDFRule(421.0, 100.0, right, 100.0),
                PDFRule(10.0, 160.0, 180.0, 160.0), PDFRule(180.0, 140.0, 220.0, 140.0), PDFRule(220.0, 160.0, 1100.0, 160.0),
            )
            val glyphs = page.glyphs + text("1ｺﾏ", 104.0, 90.0) + text("1コマ目", 264.0, 90.0) +
                text("P", 184.0, 120.0) + text("J", 184.0, 180.0)
            val first = (mondayPair("1_ZZ", "P") + mondayPair("1_ZZ", "J")).sortedBy { it.period }
            assertMondayPair(parse(page.copy(lines = lines, glyphs = glyphs)), first + mondayPair("2_YY", "J"))
        }
    }

    @Test
    fun notesBesideASlightlyShorterPeriodStayOutsideTheLastClass() {
        val page = boundaryTable()
        val lines = page.lines.filterNot { it == h(280.0) } + listOf(
            PDFRule(10.0, 280.0, 100.0, 280.0), PDFRule(100.0, 300.0, 180.0, 300.0),
            PDFRule(180.0, 282.0, 220.0, 282.0), PDFRule(220.0, 300.0, 900.0, 300.0),
            PDFRule(180.0, 320.0, 220.0, 320.0), v(180.0, 280.0, 320.0), v(220.0, 280.0, 320.0),
        )
        val result = parse(page.copy(lines = lines, glyphs = page.glyphs + text("NOTE", 184.0, 292.0)))
        assertEquals(boundaryLessons(), result.lessons)
    }

    @Test
    fun aMergedLowerSubdivisionBelongsToTheLastClass() {
        val page = boundaryTable().shiftBoundary(220.0, 10, 180.0, 220.0)
        val upper = mondayPair("2_YY", "R").take(1)
        val outer = page.lines.filterNot { it == h(280.0) }
        val bottoms = listOf(280.0, 279.75).map {
            listOf(PDFRule(10.0, 280.0, 180.0, 280.0), PDFRule(180.0, it, 220.0, it), PDFRule(220.0, 280.0, 1100.0, 280.0))
        }
        for (bottom in listOf(listOf(h(280.0))) + bottoms) {
            val divided = page.copy(
                lines = outer + bottom + listOf(v(200.0, 160.0, 252.0), PDFRule(180.0, 252.0, 220.0, 252.0)),
                glyphs = page.glyphs + text("R", 184.0, 190.0),
            )
            assertMondayPair(parse(divided), upper)
            val occupied = divided.copy(glyphs = divided.glyphs + text("Q", 184.0, 266.0))
            assertMondayPair(parse(occupied), upper + mondayPair("AI_3", "Q"))
        }
    }

    @Test
    fun aBlankFinalSubdivisionKeepsTheJointLessonInTheLastClass() {
        val page = boundaryTable()
        val lines = page.lines.filterNot { it == h(220.0) } + listOf(
            PDFRule(10.0, 220.0, 180.0, 220.0), PDFRule(180.0, 236.0, 220.0, 236.0),
            PDFRule(220.0, 220.0, 1100.0, 220.0), PDFRule(180.0, 252.0, 220.0, 252.0),
        )
        val glyphs = page.glyphs + text("J", 184.0, 190.0) + text("P", 184.0, 244.0)
        val last = (mondayPair("AI_3", "J") + mondayPair("AI_3", "P")).sortedBy { it.period }
        assertMondayPair(parse(page.copy(lines = lines, glyphs = glyphs)), mondayPair("2_YY", "J") + last)
    }

    @Test
    fun aSplitLessonKeepsItsLowestPartWhenOtherPeriodsEndHigher() {
        val page = boundaryTable()
        val lines = page.lines.filterNot { it == h(280.0) } + listOf(
            PDFRule(10.0, 280.0, 100.0, 280.0), PDFRule(100.0, 272.0, 180.0, 272.0),
            PDFRule(180.0, 280.0, 220.0, 280.0), PDFRule(220.0, 272.0, 900.0, 272.0),
            PDFRule(180.0, 240.0, 220.0, 240.0), PDFRule(180.0, 260.0, 220.0, 260.0),
        )
        val result = parse(page.copy(lines = lines, glyphs = page.glyphs + text("Q", 184.0, 274.0)))
        assertMondayPair(result, mondayPair("AI_3", "Q"))
    }

    @Test
    fun aSplitLessonReachesTheClassLabelWhenOtherPeriodsEndHigher() {
        val page = boundaryTable()
        for (common in listOf(270.0, 269.0, 268.0)) {
            val lines = page.lines.filterNot { it == h(280.0) } + listOf(
                PDFRule(10.0, 280.0, 100.0, 280.0), PDFRule(100.0, common, 180.0, common),
                PDFRule(220.0, common, 900.0, common), PDFRule(180.0, 260.0, 220.0, 260.0),
                PDFRule(180.0, 268.0, 220.0, 268.0), PDFRule(180.0, 280.0, 220.0, 280.0),
            )
            val glyphs = page.glyphs + text("P", 184.0, 264.0) + text("Q", 184.0, 274.0)
            val expected = (mondayPair("AI_3", "P") + mondayPair("AI_3", "Q")).sortedBy { it.period }
            assertMondayPair(parse(page.copy(lines = lines, glyphs = glyphs)), expected)
            // The divider between two lessons can be level with the end of the other periods.
            val two = lines.filterNot { it.y1 == 260.0 && it.y2 == 260.0 }
            assertMondayPair(parse(page.copy(lines = two, glyphs = glyphs)), expected)
        }
    }

    @Test
    fun aLowerTableDoesNotExtendTheClassColumn() {
        val page = boundaryTable()
        for (top in listOf(280.0, 290.0)) {
            val lines = page.lines + listOf(h(top), h(320.0), v(100.0, top, 320.0), v(900.0, top, 320.0))
            val glyphs = page.glyphs + text("NOTE", 70.0, 300.0) + text("N", 184.0, 300.0)
            assertEquals(boundaryLessons(), parse(page.copy(lines = lines, glyphs = glyphs)).lessons)
        }
    }

    @Test
    fun aBlankBandBelowTheLastLessonsDoesNotCountAsAnotherPart() {
        val page = boundaryTable().shiftBoundary(220.0, 10, 100.0, 220.0)
        val lessons = page.copy(glyphs = page.glyphs + text("R", 184.0, 190.0))
        for (bottom in listOf(280.0, 270.0)) {
            val lines = if (bottom == 280.0) lessons.lines else lessons.lines + PDFRule(100.0, bottom, 900.0, bottom)
            assertMondayPair(parse(lessons.copy(lines = lines)), mondayPair("2_YY", "R"))
        }
    }

    @Test
    fun eachLastPeriodUsesItsOwnBottomForJointLessons() {
        val page = boundaryTable()
        for (bottom in listOf(257.0, 263.0)) {
            val divider = 220.0 + (bottom - 220.0) / 3
            val lines = page.lines.filterNot { it == h(220.0) } + listOf(
                PDFRule(10.0, 220.0, 180.0, 220.0), PDFRule(180.0, divider, 220.0, divider),
                PDFRule(220.0, 220.0, 1100.0, 220.0), PDFRule(100.0, 262.0, 180.0, 262.0),
                PDFRule(180.0, bottom, 220.0, bottom), PDFRule(220.0, 262.0, 900.0, 262.0),
            )
            val glyphs = page.glyphs + text("J", 184.0, 190.0) + text("P", 184.0, 250.0)
            val last = (mondayPair("AI_3", "J") + mondayPair("AI_3", "P")).sortedBy { it.period }
            assertMondayPair(parse(page.copy(lines = lines, glyphs = glyphs)), mondayPair("2_YY", "J") + last)
        }
    }

    @Test
    fun aShortLastClassLabelKeepsFreePeriodsAndTheLowerPartOfASplitLesson() {
        val page = boundaryTable().shiftBoundary(220.0, 14, 100.0, 180.0)
        val lines = page.lines.filterNot { it == h(280.0) } + listOf(
            PDFRule(10.0, 260.0, 100.0, 260.0), PDFRule(100.0, 280.0, 900.0, 280.0),
            PDFRule(180.0, 262.0, 220.0, 262.0),
        )
        val glyphs = page.glyphs + text("P", 184.0, 240.0) + text("Q", 184.0, 271.0)
        val split = (mondayPair("AI_3", "P") + mondayPair("AI_3", "Q")).sortedBy { it.period }
        assertMondayPair(parse(page.copy(lines = lines, glyphs = glyphs)), split)

        val free = parse(page.copy(lines = lines, glyphs = page.glyphs.filterNot { it.text == "C" }))
        assertEquals(boundaryLessons().filterNot { it.sourceText in setOf("C", "CC") }, free.lessons)
    }

    @Test
    fun aSmallOverlapKeepsTheLessonWhenNoOtherClassReadIt() {
        val page = boundaryTable().shiftBoundary(160.0, 8, 100.0, 180.0)
            .shiftBoundary(280.0, 20, 180.0, 220.0)
        val result = parse(page.copy(
            lines = page.lines + PDFRule(180.0, 274.0, 220.0, 274.0),
            glyphs = page.glyphs + text("S", 184.0, 277.0),
        ))
        assertMondayPair(result, mondayPair("AI_3", "S"))
    }

    @Test
    fun bothBordersOfTheMiddleRowCanShiftInOppositeDirections() {
        for (offset in listOf(-11, 11)) {
            val page = boundaryTable().shiftBoundary(160.0, offset, 100.0, 900.0)
                .shiftBoundary(220.0, -offset, 100.0, 900.0)
            val result = parse(page)
            assertNull(result.strictTimetableSlots)
            assertEquals(boundaryLessons(), result.lessons)
        }
    }

    @Test
    fun aDividerAboveTheClassLabelKeepsBothLessonsAndChecksTheWholeRow() {
        for ((top, name) in listOf(100.0 to "1_ZZ", 160.0 to "2_YY")) {
            val page = timetable().replacing(top, top + 60, text("架空上段", 104.0, top + 12) + text("架空下段", 104.0, top + 42))
            for (end in listOf(140.0, 900.0)) {
                val split = page.copy(lines = page.lines + PDFRule(100.0, top + 25, end, top + 25))
                val result = parse(split)
                val first = result.lessons.filter { it.className == name && it.weekday == 1 && it.period == 1 }
                assertEquals(listOf("架空上段", "架空下段"), first.map { it.names.subject })
                assertNotNull(result.strictTimetableSlots)
                val unread = split.copy(lines = split.lines + v(103.0, top, top + 25))
                assertNull(parse(unread).strictTimetableSlots)
            }
        }
    }

    @Test
    fun aBlankBandAboveTheLessonColumnsKeepsAllLessonsAndCoverage() {
        val page = timetable()
        val merged = page.copy(lines = page.lines.map {
            if (it.horizontal && it.y1 == 100.0) PDFRule(100.0, 100.0, 900.0, 100.0) else it
        })
        val original = parse(page)
        val result = parse(merged)
        assertEquals(original.lessons, result.lessons)
        assertEquals(assertNotNull(original.strictTimetableSlots), result.strictTimetableSlots)
        val populated = merged.copy(glyphs = merged.glyphs + text("架空上段", 264.0, 90.0))
        assertEquals(Stage.gridCell, assertFailsWith<PDFParseError> { parse(populated) }.stage)
    }

    @Test
    fun onlySupplementaryPeriodHeadingsAreSkippedInTheFirstClass() {
        val page = timetable().replacing(100.0, 160.0, text("架空上段", 104.0, 112.0) + text("架空下段", 104.0, 142.0))
        val merged = page.copy(
            lines = page.lines.filterNot { it.horizontal && it.y1 == 100.0 } + listOf(
                PDFRule(100.0, 100.0, 420.0, 100.0), PDFRule(420.0, 100.0, 900.0, 100.0), PDFRule(100.0, 125.0, 140.0, 125.0),
            ),
            glyphs = page.glyphs + text("1ｺﾏ", 104.0, 90.0) + text("1コマ目", 264.0, 90.0),
        )
        val result = parse(merged)
        val first = result.lessons.filter { it.className == "1_ZZ" && it.period == 1 }
        assertEquals(listOf("架空上段", "架空下段"), first.map { it.names.subject })
        assertNotNull(result.strictTimetableSlots)
    }

    /** Only the lesson of the first period is not divided, and no heading band is printed. */
    @Test
    fun aDividerOfTheOtherPeriodsIsNotTheLowerEdgeOfAMissingHeadingBand() {
        val base = timetable()
        val cells = (1 until 20).map { 104.0 + it * 40 }
        for (band in listOf(false, true)) {
            val page = base.copy(
                lines = base.lines.filterNot { !band && it == h(100.0) }.map {
                    if (!band && it.vertical && it.y1 == 100.0) it.copy(y1 = 80.0) else it
                } + PDFRule(140.0, 118.0, 900.0, 118.0),
                glyphs = base.glyphs + cells.flatMap { text("U", it, 109.0) + text("V", it, 139.0) },
            )
            val lessons = parse(page).lessons.filter { it.className == "1_ZZ" }
            for (subject in listOf("U", "V")) assertEquals(38, lessons.count { it.names.subject == subject }, "$band $subject")
            assertEquals(2, lessons.count { it.names.subject == "架空科目Q" }, "$band")
        }
    }

    /** Neither the line of the heading band nor the divider of the lessons is drawn in the first period. */
    @Test
    fun aHeadingBandOpenInTheFirstPeriodKeepsTheUpperLessons() {
        val base = timetable()
        val cells = (1 until 20).map { 104.0 + it * 40 }
        val page = base.copy(
            lines = base.lines.filterNot { it == h(100.0) }.map {
                if (it.vertical && it.y1 == 100.0) it.copy(y1 = 80.0) else it
            } + PDFRule(140.0, 100.0, 900.0, 100.0) + PDFRule(140.0, 125.0, 900.0, 125.0),
            glyphs = base.glyphs + text("1ｺﾏ", 104.0, 90.0) + text("1コマ目", 264.0, 90.0) +
                cells.flatMap { text("U", it, 113.0) + text("V", it, 143.0) },
        )
        val lessons = parse(page).lessons.filter { it.className == "1_ZZ" }
        for (subject in listOf("U", "V")) assertEquals(38, lessons.count { it.names.subject == subject }, subject)
        assertEquals(2, lessons.count { it.names.subject == "架空科目Q" })
    }

    /** The lower line has a short gap and lies a little off the line of the class column. */
    @Test
    fun notesBelowAnInterruptedLowerLineStayOutsideTheLastClass() {
        val base = timetable()
        for (offset in listOf(-2.0, 0.0, 2.0)) for (next in listOf(true, false)) {
            fun broken(y: Double) = listOf(PDFRule(100.0, y, 187.0, y), PDFRule(189.0, y, 900.0, y))
            val page = base.copy(
                lines = base.lines.filterNot { it == h(280.0) }.map {
                    if (it.vertical && it.x1 > 100 && it.x1 < 900 && it.y1 == 100.0) it.copy(y2 = 220.0) else it
                } + PDFRule(10.0, 280.0, 100.0, 280.0) + broken(280 + offset) + (if (next) broken(284.0) else emptyList()) +
                    PDFRule(100.0, 300.0, 900.0, 300.0) + v(100.0, 280.0, 300.0) + v(900.0, 280.0, 300.0),
                glyphs = base.glyphs + text("架空注記", 480.0, 292.0),
            )
            val last = parse(page).lessons.filter { it.className == "AI_3" }
            assertEquals(40, last.size, "$offset $next")
            assertTrue(last.all { it.names == TimetableLessonNames("架空科目Z") }, "$offset $next")
        }
    }

    private fun horizontal(left: Double, y: Double, right: Double) = PDFRule(left, y, right, y)

    private fun assertTable(page: PDFPageLayout, extra: List<PDFLesson>, check: () -> Unit = {}) {
        val expected = (boundaryLessons() + extra).sortedWith(compareBy({ it.className }, { it.weekday }, { it.period }))
        assertEquals(expected, parse(page, check).lessons)
    }

    private fun lowerPair(common: Double, left: Double, right: Double, gap: Double, short: Double = 0.0): PDFPageLayout {
        val page = boundaryTable()
        val lines = page.lines.filterNot { it == h(280.0) }.map {
            if (it.vertical && it.x1 in listOf(180.0, 220.0) && it.y2 == 280.0) it.copy(y2 = 260.0) else it
        } + listOf(
            horizontal(10.0, 280.0, 100.0), horizontal(100.0, common, 180.0), horizontal(220.0, common, 900.0),
            horizontal(180.0, 260.0, 220.0), horizontal(180.0, 280.0, 220.0),
            v(180.0 + left, 260.0 + gap, 280.0 - short), v(220.0 + right, 260.0, 280.0 - short),
        )
        return page.copy(lines = lines, glyphs = page.glyphs + text("Q", 184.0, 274.0))
    }

    @Test
    fun lowerLessonsFollowOutsideBordersAcrossMergesOffsetsAndBreaks() {
        val expected = mondayPair("AI_3", "Q")
        for (common in listOf(270.0, 280.0)) {
            for (left in listOf(-0.6, 0.0, 0.6)) for (right in listOf(-0.6, 0.0, 0.6)) {
                val page = lowerPair(common, left, right, 0.0)
                assertTable(page, expected)
                assertTable(page.copy(lines = page.lines + v(200.0, 220.0, 260.0)), expected)
            }
            for (gap in listOf(0.2, 0.8, 1.0, 1.6, 2.0, 3.0)) {
                val page = lowerPair(common, 0.0, 0.0, gap)
                assertTable(page, expected)
                val separate = page.lines.map {
                    if (it == v(220.0, 260.0, 280.0)) it.copy(y1 = 260.0 + gap) else it
                } + horizontal(180.0, 260.0 + gap, 220.0)
                assertTable(page.copy(lines = separate), emptyList())
            }
        }
        for (inset in listOf(0.0, 0.95, 1.0, 1.05)) for (short in listOf(0.95, 1.0, 1.05)) {
            val page = lowerPair(260.0, 0.0, 0.0, 0.0, short)
            val lines = page.lines.map {
                if (it == horizontal(180.0, 280.0, 220.0)) it.copy(x1 = 180 + inset, x2 = 220 - inset) else it
            }
            assertTable(page.copy(lines = lines), expected)
        }
    }

    @Test
    fun shortLabelsKeepConnectedSubdivisionsAndExcludeFooters() {
        val page = boundaryTable()
        for (offset in listOf(0.0, 1.0, 1.5, 2.0, 3.0)) {
            val end = 248.5 + offset
            val lines = page.lines.filterNot { it == h(280.0) } + listOf(
                horizontal(10.0, end, 100.0), horizontal(100.0, 248.5, 900.0), horizontal(100.0, 260.0, 900.0),
            )
            val glyphs = page.glyphs.map { if (it.cy == 250.0) it.copy(y = 232.0) else it } + text("Q", 184.0, 254.0)
            assertTable(page.copy(lines = lines, glyphs = glyphs), mondayPair("AI_3", "Q"))
            val footer = lines.map {
                if (it.vertical && it.x1 > 100 && it.x1 < 900 && it.y2 == 280.0) it.copy(y2 = 248.5) else it
            }
            assertTable(page.copy(lines = footer, glyphs = glyphs), emptyList())
        }
    }

    @Test
    fun tallRowsReachTheClosingBorderAcrossBlankSubdivisions() {
        val page = boundaryTable()
        for (height in listOf(60.0, 90.0, 120.0)) {
            fun at(offset: Double) = 220 + height * offset / 120
            val lines = page.lines.filterNot { it == h(280.0) }.map {
                if (it.vertical && it.y2 == 280.0) it.copy(y2 = at(135.0)) else it
            } + listOf(
                horizontal(10.0, at(120.0), 100.0), horizontal(100.0, at(100.0), 180.0),
                horizontal(220.0, at(100.0), 900.0),
            ) + listOf(80.0, 110.0, 135.0).map { horizontal(180.0, at(it), 220.0) }
            val glyphs = page.glyphs.map {
                if (it.cx < 100 && it.cy == 250.0) it.copy(y = at(60.0) - 3) else it
            } + text("P", 184.0, at(40.0)) + text("Q", 184.0, at(126.0))
            assertTable(page.copy(lines = lines, glyphs = glyphs), mondayPair("AI_3", "P") + mondayPair("AI_3", "Q"))
        }
    }

    @Test
    fun aSpanningActivityDoesNotConnectToAnotherBoxByProximity() {
        val page = boundaryTable()
        val base = page.lines.filterNot { it == h(280.0) }.map {
            if (it.vertical && it.x1 > 100 && it.y2 == 280.0) it.copy(y2 = 220.0) else it
        } + listOf(horizontal(10.0, 280.0, 100.0), horizontal(100.0, 260.0, 900.0), horizontal(100.0, 280.0, 900.0))
        val glyphs = page.glyphs.filterNot { it.cx > 100 && it.cy > 220 } + text("P", 184.0, 240.0) + text("NOTE", 184.0, 271.0)
        val expected = boundaryLessons().filterNot { it.className == "AI_3" } + (0 until 40).map {
            PDFLesson("AI_3", it / 8 + 1, it % 8 + 1, TimetableLessonNames("P"), "P", 1)
        }
        for (gap in listOf(0.0, 0.2, 0.6, 0.8, 1.0, 1.5, 1.6, 2.0)) {
            for (overhang in listOf(0.0, 0.2, 0.6)) {
                val lines = base + horizontal(100.0, 260.0 + gap, 900.0) + listOf(100.0, 900.0).flatMap {
                    listOf(v(it, 220.0, 260.0 + overhang), v(it, 260.0 + gap, 280.0))
                }
                assertEquals(expected, parse(page.copy(lines = lines, glyphs = glyphs)).lessons)
            }
            val merged = lowerPair(270.0, 0.0, 0.0, gap)
            assertTable(merged.copy(lines = merged.lines + v(200.0, 220.0, 260.0)), mondayPair("AI_3", "Q"))
        }
    }

    @Test
    fun gapsAtTheSamePeriodCentreDoNotAdmitTheBoxBelow() {
        val page = boundaryTable()
        for (table in listOf(false, true)) for (note in listOf(false, true)) {
            fun rule(y: Double, broken: Boolean) = if (broken) listOf(horizontal(10.0, y, 188.0), horizontal(192.0, y, 900.0))
                else listOf(h(y))
            val lines = page.lines - h(280.0) + rule(280.0, table) + rule(282.0, note) +
                listOf(h(310.0), v(100.0, 282.0, 310.0), v(900.0, 282.0, 310.0))
            assertTable(page.copy(lines = lines, glyphs = page.glyphs + text("NOTE", 188.0, 295.0)), emptyList())
        }
    }

    private fun jointPage(height: Double, dividers: List<PDFRule>): PDFPageLayout {
        val page = boundaryTable()
        val lines = page.lines.filterNot { it == h(160.0) || it == h(220.0) } + listOf(
            horizontal(10.0, 160.0, 180.0), horizontal(220.0, 160.0, 1100.0), h(160 + height),
        ) + dividers
        val glyphs = page.glyphs.map {
            if (it.cy == 190.0) it.copy(y = 157 + height / 2) else it
        } + text("J", 184.0, 140.0)
        return page.copy(lines = lines, glyphs = glyphs)
    }

    @Test
    fun adjoiningPeriodsShowWhichLineDividesTheClass() {
        val upper = mondayPair("1_ZZ", "J")
        val middle = mondayPair("2_YY", "J")
        for (divider in listOf(144.0, 176.0)) {
            val page = jointPage(60.0, listOf(horizontal(180.0, divider, 220.0)))
            val glyphs = page.glyphs.map {
                if (it.text == "J" && divider < 160) it.copy(y = 179.0) else it
            }
            val isolated = page.copy(glyphs = glyphs)
            val single = if (divider < 160) middle else upper
            assertTable(isolated, single)
            assertTable(isolated.copy(lines = page.lines + horizontal(260.0, divider, 300.0)), single)
            for (side in listOf(horizontal(140.0, divider, 180.0), horizontal(220.0, divider, 260.0))) {
                assertTable(isolated.copy(lines = page.lines + side), upper + middle)
            }
        }
        val step = jointPage(60.0, listOf(horizontal(140.0, 175.5, 200.0), horizontal(200.0, 176.5, 260.0)))
        assertTable(step, upper + middle)
    }

    @Test
    fun aDisplacedLineUnderSeparateCellsDiffersFromOneUnderAMergedLesson() {
        val page = jointPage(32.0, emptyList())
        val lines = page.lines - horizontal(220.0, 160.0, 1100.0) + listOf(
            horizontal(260.0, 160.0, 1100.0), horizontal(180.0, 171.0, 260.0),
        )
        fun pair(name: String, subject: String) = (7..8).map {
            PDFLesson(name, 1, it, TimetableLessonNames(subject), subject, 1)
        }
        val separate = page.copy(lines = lines, glyphs = page.glyphs + text("K", 224.0, 140.0))
        assertTable(separate, mondayPair("1_ZZ", "J") + pair("1_ZZ", "K"))
        val merged = page.copy(lines = lines - v(220.0, 100.0, 280.0))
        assertTable(merged, listOf("1_ZZ", "2_YY").flatMap { mondayPair(it, "J") + pair(it, "J") })
    }

    @Test
    fun unevenPeriodEndsDetermineTheShareEvenWithATrailingBlankBand() {
        val page = boundaryTable().shiftBoundary(220.0, 12, 180.0, 220.0)
        val glyphs = page.glyphs + text("J", 184.0, 190.0) + text("P", 184.0, 245.0)
        for (bottom in listOf(258.0, 268.0)) for (band in listOf(false, true)) {
            val lines = page.lines - h(280.0) + listOf(
                horizontal(10.0, 280.0, 100.0), horizontal(100.0, 272.0, 180.0),
                horizontal(180.0, bottom, 220.0), horizontal(220.0, 272.0, 900.0),
            )
            val closing = if (band) lines + horizontal(100.0, 290.0, 900.0) +
                (0..20).map { v(100 + it * 40.0, 280.0, 290.0) } + v(160.0, 280.0, 290.0) else lines
            val joint = if (bottom == 258.0) mondayPair("AI_3", "J") else emptyList()
            assertTable(page.copy(lines = closing, glyphs = glyphs),
                mondayPair("2_YY", "J") + joint + mondayPair("AI_3", "P"))
        }
    }

    @Test
    fun anIsolatedLastSubdivisionNeedsContinuousSidesBeyondTheLabel() {
        val page = boundaryTable()
        val lines = page.lines - h(280.0) + listOf(
            horizontal(10.0, 260.0, 100.0), horizontal(100.0, 274.0, 180.0),
            horizontal(220.0, 274.0, 900.0), horizontal(180.0, 242.0, 220.0),
            horizontal(180.0, 262.0, 220.0), horizontal(180.0, 278.0, 220.0),
        )
        val glyphs = page.glyphs + text("P", 184.0, 252.0) + text("Q", 184.0, 270.0)
        val first = mondayPair("AI_3", "P")
        assertTable(page.copy(lines = lines, glyphs = glyphs), first + mondayPair("AI_3", "Q"))
        val detached = lines - v(180.0, 100.0, 280.0) + v(180.0, 100.0, 262.0) + v(180.0, 262.0, 278.0)
        assertTable(page.copy(lines = detached, glyphs = glyphs), first)
    }

    @Test
    fun theNextTablesTopCannotCloseANoteBelowAShortPeriod() {
        val page = boundaryTable()
        val lines = page.lines - h(280.0) + listOf(
            horizontal(10.0, 280.0, 100.0), horizontal(100.0, 278.0, 180.0),
            horizontal(180.0, 275.0, 220.0), horizontal(220.0, 278.0, 900.0),
            h(310.0), h(330.0), v(180.0, 310.0, 330.0), v(220.0, 310.0, 330.0),
        )
        val glyphs = page.glyphs + text("P", 184.0, 250.0) + text("Q", 184.0, 294.0)
        val first = mondayPair("AI_3", "P")
        assertTable(page.copy(lines = lines, glyphs = glyphs), first)
        val connected = lines + v(180.0, 275.0, 310.0) + v(220.0, 275.0, 310.0)
        assertTable(page.copy(lines = connected, glyphs = glyphs), first + mondayPair("AI_3", "Q"))
    }

    @Test
    fun jointMembershipFollowsTheEntireDividerUpToAnIndependentBorder() {
        val upper = mondayPair("1_ZZ", "J")
        val middle = mondayPair("2_YY", "J")
        for (height in listOf(32.0, 36.0, 40.0, 60.0)) {
            val short = if (height == 60.0) 177.4 else 170.0
            val long = if (height == 60.0) 178.4 else 171.25
            for ((left, right) in listOf(short to long, long to short)) {
                for (join in listOf(185.0, 189.75, 190.25, 200.0, 209.75, 210.25, 215.0)) {
                    val page = jointPage(height, listOf(horizontal(180.0, left, join), horizontal(join, right, 220.0)))
                    assertTable(page, if (height == 40.0) upper else upper + middle)
                }
                val separate = jointPage(height, listOf(
                    horizontal(180.0, left, 200.0), horizontal(200.0, right, 220.0), v(200.0, 100.0, 160 + height),
                ))
                val expected = when (height) {
                    32.0 -> middle
                    40.0 -> emptyList()
                    else -> listOf(if (left == long) middle.first() else middle.last())
                }
                assertTable(separate.copy(glyphs = separate.glyphs + text("J", 204.0, 140.0)), upper + expected)
            }
        }
    }

    @Test
    fun theLastClassLabelAndALowerBoxCannotChangeJointMembership() {
        val page = boundaryTable()
        val lines = page.lines.filterNot { it == h(220.0) || it == h(280.0) } +
            listOf(220.0, 280.0).flatMap { listOf(horizontal(10.0, it, 180.0), horizontal(220.0, it, 1100.0)) } +
            listOf(238.0, 272.0, 300.0).map { horizontal(180.0, it, 220.0) } +
            listOf(v(180.0, 272.0, 300.0), v(220.0, 272.0, 300.0))
        for (centre in listOf(230.0, 250.0, 275.0)) {
            val glyphs = page.glyphs.map {
                if (it.cx < 100 && it.cy == 250.0) it.copy(y = centre - 3) else it
            } + text("J", 184.0, 190.0) + text("P", 184.0, 250.0)
            assertTable(page.copy(lines = lines, glyphs = glyphs),
                mondayPair("2_YY", "J") + mondayPair("AI_3", "J") + mondayPair("AI_3", "P"))
        }
    }

    @Test
    fun threeQuarterOverlapIsStableWithFractionalCoordinates() {
        val upper = mondayPair("1_ZZ", "J")
        for (unit in listOf(4.0, 4.2, 4.5)) for (shift in listOf(0.0, 0.35)) {
            for (loss in listOf(0.0, 1.0)) {
                val first = 160 + 3 * unit - loss
                val page = jointPage(60.0, listOf(horizontal(180.0, first, 220.0), horizontal(180.0, first + 4 * unit, 220.0)))
                val moved = page.copy(
                    glyphs = page.glyphs.map { it.copy(y = it.y + shift) },
                    lines = page.lines.map { it.copy(y1 = it.y1 + shift, y2 = it.y2 + shift) },
                )
                assertTable(moved, if (loss == 0.0) upper + mondayPair("2_YY", "J") else upper)
            }
        }
    }

    @Test
    fun displacedHeadingSegmentsLeaveTheUpperLessonAndJointPeriodsIntact() {
        val page = boundaryTable()
        val base = page.lines.filterNot { it == h(100.0) || it == h(160.0) }.map {
            if (it.vertical && it.y1 == 100.0) it.copy(y1 = 80.0) else it
        } + listOf(
            horizontal(10.0, 160.0, 180.0), horizontal(180.0, 140.0, 220.0), horizontal(220.0, 160.0, 1100.0),
            horizontal(100.0, 120.0, 140.0),
        )
        val glyphs = page.glyphs + text("1コマ", 104.0, 90.0) + text("1コマ目", 264.0, 90.0) +
            text("P", 184.0, 120.0) + text("J", 184.0, 180.0) + text("T", 104.0, 110.0)
        val extra = mondayPair("1_ZZ", "P") + mondayPair("1_ZZ", "J") + mondayPair("2_YY", "J")
        val expected = boundaryLessons().toMutableList().apply {
            add(1, PDFLesson("1_ZZ", 1, 2, TimetableLessonNames("T"), "T", 1))
            add(0, PDFLesson("1_ZZ", 1, 1, TimetableLessonNames("T"), "T", 1))
        }
        for (offset in listOf(-2.5, -1.25, 1.25, 2.5)) for (gap in listOf(110.0, 270.0, 420.0)) {
            val left = horizontal(100.0, 100.0, gap - 2)
            val right = horizontal(gap + 2, 100 + offset, 900.0)
            val variants = if (gap == 420.0) listOf(listOf(left), listOf(right), listOf(left, right)) else listOf(listOf(left, right))
            for (rules in variants) {
                val actual = parse(page.copy(lines = base + rules, glyphs = glyphs)).lessons
                assertEquals((expected + extra).sortedWith(compareBy({ it.className }, { it.weekday }, { it.period })), actual)
            }
        }
    }

    @Test
    fun partialAndDisplacedLessonDividersDoNotDefineAHeadingBand() {
        val page = boundaryTable()
        for (start in listOf(100.0, 120.0)) {
            val lines = page.lines + horizontal(start, 125.0, 419.0) + horizontal(421.0, 126.25, 900.0)
            val glyphs = page.glyphs + text("T", 184.0, 112.0) + text("P", 184.0, 142.0)
            assertTable(page.copy(lines = lines, glyphs = glyphs), mondayPair("1_ZZ", "T") + mondayPair("1_ZZ", "P"))
        }
    }

    /** Count source inspections so a quadratic regression fails before exhausting the test timeout. */
    private class CountedRules(private val source: List<PDFRule>) : AbstractList<PDFRule>() {
        override val size get() = source.size
        var reads = 0
            private set

        override fun get(index: Int): PDFRule {
            check(++reads <= size * 8) { "Repeated page scan" }
            return source[index]
        }
    }

    @Test
    fun repeatedAndCloselySpacedRulesNeedOnlyBoundedPageScans() {
        val page = boundaryTable()
        val glyphs = page.glyphs.map { if (it.cy == 250.0) it.copy(y = 237.0) else it }
        for (count in listOf(1000, 10000, 90000, 100_000 - page.lines.size - 1)) for (distinct in listOf(false, true)) {
            val extra = List(count) { horizontal(100.0, 260.0 + if (distinct) it / 10000.0 else 0.0, 900.0) }
            val rules = CountedRules(extra + horizontal(100.0, 250.0, 900.0) + page.lines)
            assertTable(page.copy(lines = rules, glyphs = glyphs), emptyList())
            assertTrue(rules.reads <= 8 * rules.size)
        }
    }

    private fun subdividedTable(count: Int, padding: Int): PDFPageLayout {
        val page = boundaryTable()
        val end = 270.0 + count * 3
        val lines = List(padding) { horizontal(100.0, 250.0, 900.0) } +
            List(count) { horizontal(100.0, 260.0 + it * 3, 900.0) } +
            page.lines.filterNot { it == h(280.0) }.map {
                if (it.vertical && it.y2 == 280.0) it.copy(y2 = end) else it
            } + listOf(
                v(200.0, 220.0, end - 13), h(end), horizontal(100.0, end + 2, 900.0),
                v(100.0, end + 2, end + 20), v(900.0, end + 2, end + 20), horizontal(100.0, end + 20, 900.0),
            )
        val glyphs = page.glyphs.map { if (it.cy == 250.0) it.copy(y = 237.0) else it } +
            text("Q", 184.0, end - 6) + text("NOTE", 184.0, end + 10)
        return page.copy(height = 4000.0, lines = lines, glyphs = glyphs)
    }

    @Test
    fun manySubdivisionsReachTheMergedLessonAndStopBeforeTheNote() {
        for (count in listOf(300, 1000)) {
            val page = subdividedTable(count, 98000)
            val rules = CountedRules(page.lines)
            assertTable(page.copy(lines = rules), mondayPair("AI_3", "Q"))
            assertTrue(rules.reads <= 8 * rules.size)
        }
    }

    @Test
    fun cancellationEscapesBothIndexConstructionAndTheLastRowWalk() {
        val page = subdividedTable(1000, 0)
        // The first period alone has 1,000 connected subdivisions.
        for (stop in listOf(10, 1700)) {
            var checks = 0
            val error = assertFailsWith<PDFParseError> {
                parse(page) {
                    if (++checks == stop) throw PDFParseError(PDFParseError.Code.cancelled)
                }
            }
            assertEquals(PDFParseError.Code.cancelled, error.code)
            assertEquals(stop, checks)
        }
    }

    @Test
    fun anUnreadStripDoesNotProveAnEmptySlot() {
        val complete = parse(timetable())
        val page = timetable()
        val separated = page.copy(lines = page.lines + v(103.0, 100.0, 160.0), glyphs = page.glyphs + text("未", 100.4, 112.0, 1.0))
        val partial = parse(separated)
        assertNotNull(complete.strictTimetableSlots)
        assertEquals(complete.lessons, partial.lessons)
        assertNull(partial.strictTimetableSlots)
    }

    @Test
    fun usesTheFirstYearAndKeepsMissingTrailingFieldsEmpty() {
        val page = timetable()
        assertEquals(2032, parse(page.copy(glyphs = page.glyphs + text("2040年度", 500.0, 20.0))).schoolYear)
        val lesson = parse(parallelFields(listOf("架空項目A", "架空項目B"))).lesson("2_YY")
        assertEquals(TimetableLessonNames("架空項目A", "架空項目B", ""), lesson.names)
        assertEquals("架空項目A\n架空項目B", lesson.sourceText)
    }

    @Test
    fun unalignedParallelFieldsStopTheWholeTable() {
        val error = assertFailsWith<PDFParseError> {
            parse(parallelFields(listOf("架空科目A・架空科目B", "架空教員A・架空教員B", "架空室A")))
        }
        assertEquals(PDFParseError.Code.ambiguous to Stage.parallelLessons, error.code to error.stage)
        assertEquals(2, error.cell?.classRow)
        val emptySubject = assertFailsWith<PDFParseError> { parse(parallelFields(listOf("・架空科目B", "教員A・教員B", "室A・室B"))) }
        assertEquals(Stage.emptySubject, emptySubject.stage)
        val page = timetable()
        val damaged = page.copy(glyphs = page.glyphs.map { if (it.cx > 50 && it.cx < 100 && it.text == "Y") it.copy(text = "?") else it })
        assertFailsWith<PDFParseError> { parse(damaged) }
    }

    @Test
    fun aSingleCompoundFieldStaysLiteral() {
        val single = listOf("架空科目A", "架空教員A", "架空室A")
        val compound = listOf("架空科目A・架空科目B", "架空教員A・架空教員B", "架空室A・架空室B")
        for (role in 0..2) {
            val fields = single.mapIndexed { index, value -> if (index == role) compound[index] else value }
            val lessons = parse(parallelFields(fields)).lessons.filter { it.className == "2_YY" }
            assertEquals(listOf(1, 2), lessons.map { it.period })
            assertTrue(lessons.all { listOf(it.names.subject, it.names.teacher, it.names.room) == fields })
        }
    }

    @Test
    fun onlyRepeatedHalfwidthVoicingMarksOfARoomCollapse() {
        val cases = mapOf(
            "架空室ｶﾞﾞﾞ" to "架空室ｶﾞ", "架空室ﾊﾟﾟ" to "架空室ﾊﾟ", "架空室ﾞﾞ" to "架空室ﾞﾞ", "架空室ｶﾞﾟﾟ" to "架空室ｶﾞﾟﾟ",
            "架空室ｶﾞXﾞﾞ" to "架空室ｶﾞXﾞﾞ", "架空室か\u3099\u3099" to "架空室か\u3099\u3099",
        )
        for ((input, expected) in cases) assertEquals(expected, PDF239TimetableRoomText.collapsingRepeatedVoicingMarks(input))
    }

    @Test
    fun tallTypeKeepsTheOrderOfTheLines() {
        val expected = listOf("架空科目A", "架空教員B", "架空教室C")
        val tops = listOf(114.0, 110.0, 142.0)
        val heights = listOf(4.0, 30.0, 6.0)
        for (split in listOf(false, true)) {
            val glyphs = expected.flatMapIndexed { row, value ->
                value.mapIndexed { index, character ->
                    val line = row * 10 + if (split && index >= 2) 1 else 0
                    PDFGlyph("$character", 104 + index * 4.0, tops[row], 4.0, heights[row], line, row * 100 + index)
                }
            }
            val page = timetable().replacing(100.0, 160.0, glyphs)
            assertEquals(expected, PDF239Grid(page).timetableText(PDFBox(100.0, 100.0, 140.0, 160.0)))
            assertEquals(expected.joinToString("\n"), parse(page).lesson("1_ZZ").sourceText)
        }
    }

    @Test
    fun sourceOrderKeepsOverlappingLinesOfMixedSizeSeparate() {
        val expected = listOf("架空αQⅣ", "架空担当R", "架空部屋S")
        val glyphs = expected.flatMapIndexed { row, value ->
            value.mapIndexed { i, character ->
                PDFGlyph("$character", 109.0, 110 + row * 1.5, 5.0, if (i % 2 == 0) 7.0 else 3.0, row, (2 - row) * 100 + i)
            }
        }
        assertEquals(expected.joinToString("\n"), parse(timetable().replacing(100.0, 160.0, glyphs)).lesson("1_ZZ").sourceText)
    }

    @Test
    fun lineFragmentsJoinOnlyWhenAlignedAndInOrder() {
        val box = PDFBox(0.0, 0.0, 100.0, 100.0)
        val left = PDFGlyph("架空", 10.0, 10.0, 8.0, 6.0, 0, 2)
        val right = PDFGlyph("Q", 19.0, 10.0, 4.0, 6.0, 1, 1)
        fun grid(vararg glyphs: PDFGlyph) = PDF239Grid(PDFPageLayout(100.0, 100.0, glyphs.toList(), emptyList()))
        assertEquals(listOf("架空Q"), grid(right, left).timetableText(box))
        assertEquals(2, grid(right, left).text(box).size)
        val overlap = assertFailsWith<PDFParseError> { grid(left, right.copy(x = 12.0)).timetableText(box) }
        assertEquals(Stage.fragmentOverlap, overlap.stage)
        assertEquals(listOf("架空", "Q"), grid(right.copy(y = 11.2), left).timetableText(box))
        assertEquals(2, grid(right.copy(height = 4.0), left).timetableText(box).size)
        // A small overhang is accepted while the text order agrees with the positions.
        assertEquals(listOf("架空Q"), grid(left, right.copy(x = 17.0, sourceOrder = 3)).timetableText(box))
        assertFailsWith<PDFParseError> { grid(left, right.copy(x = 17.0)).timetableText(box) }
    }

    @Test
    fun incompleteOrRepeatedSourceOrderIsAmbiguous() {
        val a = PDFGlyph("架", 10.0, 10.0, 5.0, 6.0, 0, 1)
        for (b in listOf(a.copy(text = "空"), a.copy(sourceOrder = null), a.copy(sourceLine = null, sourceOrder = 2))) {
            assertFailsWith<PDFParseError> { PDF239Grid.contentRows(listOf(a, b)) }
        }
    }

    @Test
    fun firstYearLessonsMoveToTheDepartmentNamedInTheRawSubject() {
        val subjects = mapOf(
            "架空科目（CN）" to "1_CN", "CN架空CN" to "1_CN", "架空IT演習" to "1_IT", "架空科目 ES" to "1_ES", "架空CN／IT" to "1_1",
            "CN ES IT" to "1_1", "架空科目" to "1_1", "架空 DESIGN" to "1_1", "架空科目 it" to "1_1",
        )
        for ((subject, expected) in subjects) for (source in listOf("1_1", "1_2", "2_CN", "AI_1")) {
            val names = TimetableLessonNames(subject, "架空CN", "架空IT", subjectFullName = "架空正式ES")
            val original = PDFLesson(source, 1, 1, names, "$subject\n架空CN\n架空IT", 1)
            val moved = PDFClassAssignment.assign(original)
            assertEquals(if (source.startsWith("1_") && expected != "1_1") expected else source, moved.className)
            assertEquals(names, moved.names)
            assertEquals(moved, PDFClassAssignment.assign(moved))
            assertEquals(source.takeIf { it != moved.className }, moved.sourceClassName)
        }
    }

    @Test
    fun pageTextKeepsSupplementaryCharactersAndVoicingMarksTogether() {
        val prefix = "あ".repeat(127)
        for (character in listOf("𠮷", "か\u3099")) {
            val line = prefix + character + "い"
            val parts = PDFDisplayText.pageLines("\n$line\r\n ")
            assertEquals(listOf(prefix, character + "い"), parts)
            assertEquals(line, parts.joinToString(""))
            for (part in parts) part.encodeToByteArray(throwOnInvalidSequence = true)
        }
        val long = "か" + "\u3099".repeat(300)
        val parts = PDFDisplayText.pageLines(long)
        assertTrue(parts.all { it.length in 1..128 })
        assertEquals(long, parts.joinToString(""))
    }

    @Test
    fun displayBreaksAreRemovedWithoutChangingTheStoredText() {
        assertEquals("架空科目Q架空教員R架空部屋S", PDFDisplayText.continuous("架空\r\n科目Q\n架空教員R\u2028架空部屋S"))
    }
}
