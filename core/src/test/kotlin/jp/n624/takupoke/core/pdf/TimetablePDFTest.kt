package jp.n624.takupoke.core.pdf

import java.time.LocalDate
import jp.n624.takupoke.core.home.HomeSchedule
import jp.n624.takupoke.core.materials.MaterialKind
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
        val short = page.copy(
            lines = page.lines.map { if (it == h(220.0)) h(200.0) else it },
            glyphs = page.glyphs.map { if (it.cy == 190.0) it.copy(y = it.y - 10) else it },
        )
        for (offset in listOf(-11, 11)) {
            val result = parse(short.shiftBoundary(160.0, offset, 100.0, 180.0))
            assertNull(result.strictTimetableSlots)
            assertEquals(boundaryLessons(), result.lessons)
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
            val glyphs = page.glyphs + text("P", 184.0, 240.0) + text("NOTE", 184.0, 273.0)
            assertMondayPair(parse(page.copy(lines = lines, glyphs = glyphs)), mondayPair("AI_3", "P"))
        }
    }

    @Test
    fun aMergedBlankPartKeepsTheLessonsBelowIt() {
        val page = boundaryTable()
        val borders = page.lines.filter { it.vertical && it.x1 in listOf(180.0, 220.0) && it.y1 >= 100.0 }
        val glyphs = page.glyphs.filterNot { it.text in setOf("C", "Y") } + text("Q", 184.0, 272.0)
        for (offset in listOf(0.0, 0.75)) {
            val lines = page.lines - borders.toSet() + borders.flatMap { listOf(it.copy(y2 = 252.0), it.copy(y1 = 264.0)) } + listOf(
                PDFRule(140.0, 252.0, 260.0, 252.0), PDFRule(180.0, 264.0, 220.0, 264.0),
                PDFRule(140.0, 264.0 + offset, 180.0, 264.0 + offset), PDFRule(220.0, 264.0 + offset, 260.0, 264.0 + offset),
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
        for (bottom in listOf(280.0, 279.75)) {
            val divided = page.copy(
                lines = page.lines.filterNot { it == h(280.0) } + listOf(
                    v(200.0, 160.0, 252.0), PDFRule(180.0, 252.0, 220.0, 252.0),
                    PDFRule(10.0, 280.0, 180.0, 280.0), PDFRule(180.0, bottom, 220.0, bottom),
                    PDFRule(220.0, 280.0, 1100.0, 280.0),
                ),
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
