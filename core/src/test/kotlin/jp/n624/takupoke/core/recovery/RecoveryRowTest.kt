package jp.n624.takupoke.core.recovery

import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.pdf.PDFGlyph
import jp.n624.takupoke.core.pdf.PDFPageLayout
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.pdf.PDFRule
import jp.n624.takupoke.core.special.TimetableLessonNames
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class RecoveryRowTest {
    private val week = RecoveryDocumentKind.timetable
    private val hash = RecoveryFixtures.digest
    private val one = listOf("架空科目A", "架空教員A", "架空室A")
    private val two = one.map { "$it・${it.dropLast(1)}B" }
    private val labels = listOf("科目：", "教員：", "教室：")
    private val page = RecoveryFixtures.pages("week-plain").single()

    private fun PDFPageLayout.write(lines: List<String>, centers: List<Double>): PDFPageLayout {
        val added = lines.flatMapIndexed { index, value ->
            value.mapIndexed { i, c ->
                PDFGlyph(c.toString(), 102.0 + i * 2, centers[index] - 2, 2.0, 4.0, 900 + index, 9000 + 30 * index + i)
            }
        }
        return copy(glyphs = glyphs + added)
    }

    private fun body(lines: List<String>) = page.write(lines, listOf(90.0, 101.0, 112.0))
    private fun build(input: PDFPageLayout) = RecoveryDocumentBuilder.build(listOf(input), week, hash)

    private fun verify(input: PDFPageLayout, expected: List<List<String>>, row: Int = 1): RecoveryCell {
        val (doc, result) = RecoveryEngine.recover(listOf(input), week, hash)
        assertEquals(3, doc.classes.size)
        assertEquals(120, doc.requiredSlots.distinct().size)
        assertEquals(120, doc.cells.flatMap { it.slots }.size)
        assertEquals(RecoveryValidator.metadata, result.metadata)
        assertEquals(emptyList(), RecoveryValidator.validate(doc, result).errors)
        val actual = RecoveryConversion.timetable(RecoveryFixtures.preview(doc, result, SchoolDataPeriod(2026, 1))).lessons
        assertEquals(expected.size + 1, actual.size)
        assertEquals(TimetableLessonNames("架空科目甲", "架空教員乙", "架空室丙"), actual.single { it.weekday == 2 }.names)
        val name = "1_$row"
        assertEquals(expected.map { TimetableLessonNames(it[0], it[1], it[2]) }, actual.filter {
            it.className == name && it.weekday == 1 && it.period == 1
        }.map { it.names })
        return doc.cells.single { it.slots == listOf(RecoverySlot(name, "1", 1)) }.also {
            assertEquals(expected.size, it.parallelCount)
        }
    }

    @Test
    fun allThreeSeparatorsAreRequiredForTwoLessons() {
        val cell = verify(body(two), listOf(one, one.map { it.dropLast(1) + "B" }))
        assertEquals(setOf("subject", "teacher", "room"), cell.parallelSeparators.keys)
        for (single in -1..2) for (labelled in listOf(true, false)) {
            if (!labelled && single == -1) continue
            val fields = two.mapIndexed { i, value ->
                (if (labelled) labels[i] else "") + if (i == single) one[i] else value
            }
            val error = assertFailsWith<PDFParseError> { build(body(fields)) }
            assertEquals(PDFParseError.Code.ambiguous, error.code)
            assertEquals(PDFParseError.Stage.parallelLessons, error.stage)
        }
    }

    @Test
    fun oneCompoundFieldRemainsLiteralWithOrWithoutLabels() {
        for (role in one.indices) {
            val fields = one.toMutableList().apply { set(role, two[role]) }
            verify(body(fields), listOf(fields))
            verify(body(labels.zip(fields) { label, field -> label + field }), listOf(fields))
        }
    }

    @Test
    fun reorderedLabelsProveEachFieldIndependently() {
        val cell = verify(body(listOf("教員:架空担当R", "教室:架空室S", "科目:架空科目T")), listOf(listOf("架空科目T", "架空担当R", "架空室S")))
        assertEquals(RecoveryBindingMode.roleProposal, cell.bindingMode)
        assertEquals(RecoveryRole.entries.toSet(), cell.roleScopes.map { it.role }.toSet())
        for (label in RecoveryRole.teacher.labels) for (values in listOf(listOf("A", "C", "E"), listOf("A・B", "C・D", "E・F"))) {
            val input = body(listOf("$label:${values.first()}") + values.drop(1))
            val error = assertFailsWith<Exception> { build(input) }
            assertTrue(error is PDFParseError && error.code == PDFParseError.Code.ambiguous ||
                error is RecoveryException && error.failure == RecoveryFailure.RolesUnresolved)
        }
    }

    @Test
    fun upperPartAboveTheClassLabelIsStillALesson() {
        fun move(y: Double) = if (y < 80) y else 100 + (y - 80) * 4 / 3
        val resized = page.copy(
            lines = page.lines.map { it.copy(y1 = move(it.y1), y2 = move(it.y2)) },
            glyphs = page.glyphs.map { it.copy(y = move(it.cy) - it.height / 2) },
        )
        val fields = listOf("S", "T").map { suffix -> one.map { it.dropLast(1) + suffix } }
        for (row in 1..2) {
            val top = 100.0 + (row - 1) * 60
            val divided = resized.copy(lines = resized.lines + PDFRule(100.0, top + 25, 140.0, top + 25))
            val cell = verify(divided.write(fields.flatten(), listOf(6, 13, 20, 33, 42, 51).map { top + it }), fields, row)
            assertEquals(RecoveryBox(100.0, top, 40.0, 60.0), cell.box)
        }
    }

    @Test
    fun invalidTermAndOffscreenTableFailBeforeAdoption() {
        val combined = page.glyphs.filterNot { it.text == "期" }.map { if (it.text == "前") it.copy(text = "前期", y = 30.0) else it }
        assertEquals(PDFParseError.Code.ambiguous, assertFailsWith<PDFParseError> { build(page.copy(glyphs = combined)) }.code)
        val shifted = page.copy(
            glyphs = page.glyphs.map { it.copy(x = it.x + 3000) },
            lines = page.lines.map { it.copy(x1 = it.x1 + 3000, x2 = it.x2 + 3000) },
        )
        assertEquals(PDFParseError.Stage.rasterInput, assertFailsWith<PDFParseError> { build(shifted) }.stage)
    }

    @Test
    fun duplicateGlyphsRetainAllIndicesAndIndexingIsCancellable() {
        val a = PDFGlyph("A", 10.0, 20.0, 4.0, 8.0, sourceOrder = 0)
        val b = a.copy(sourceOrder = 1)
        val c = a.copy(x = 20.0)
        val index = RecoverySheet(page.copy(glyphs = listOf(a, b, a, c)), 1, week, {}).index
        assertEquals(listOf(0, 2), index[RecoverySheet.identity(a)])
        assertEquals(listOf(1), index[RecoverySheet.identity(b)])
        assertEquals(listOf(3), index[RecoverySheet.identity(c)])
        val stop = PDFParseError(PDFParseError.Code.cancelled)
        var checks = 0
        val dense = page.copy(glyphs = List(100000) { a })
        assertSame(stop, assertFailsWith<PDFParseError> { RecoverySheet(dense, 1, week) { if (++checks == 2) throw stop } })
        assertEquals(2, checks)
    }

    @Test
    fun onlyAnAdoptionStorageFailureRetainsThePreview() {
        val stage = PDFParseError.Stage.lessonLines
        val error = RecoveryFailure.of(PDFParseError(PDFParseError.Code.ambiguous, stage = stage))
        assertEquals(RecoveryFailure.Ambiguous(stage), error)
        assertTrue(stage.userLabel in error.message)
        val unknown = RecoveryFailure.of(IllegalArgumentException("架空.pdf"))
        assertFalse("架空" in unknown.message)
        for (failure in listOf(error, unknown, RecoveryFailure.Cancelled, RecoveryFailure.Storage,
            RecoveryFailure.AdoptionCancelled, RecoveryFailure.AdoptionTargetChanged, RecoveryFailure.AdoptionStorageFailure)) {
            assertEquals(failure == RecoveryFailure.AdoptionStorageFailure, failure.canRetrySameInput)
        }
    }

    @Test
    fun bothPartsMustCoverTheSamePeriods() {
        fun move(y: Double) = if (y < 80) y else 100 + (y - 80) * 4 / 3
        val lines = page.lines.filterNot { it.vertical && it.x1 == 140.0 }
            .map { it.copy(y1 = move(it.y1), y2 = move(it.y2)) } +
            listOf(PDFRule(140.0, 60.0, 140.0, 100.0), PDFRule(140.0, 160.0, 140.0, 280.0), PDFRule(100.0, 125.0, 180.0, 125.0))
        val fields = listOf("S", "T").flatMap { suffix -> one.map { it.dropLast(1) + suffix } }
        val wide = page.copy(lines = lines, glyphs = page.glyphs.map { it.copy(y = move(it.cy) - it.height / 2) })
            .write(fields, listOf(106.0, 113.0, 120.0, 133.0, 142.0, 151.0))
        val (doc, result) = RecoveryEngine.recover(listOf(wide), week, hash)
        assertEquals(120, doc.requiredSlots.distinct().size)
        val cell = doc.cells.single { it.box.x == 100.0 && it.box.y == 100.0 }
        assertEquals(listOf(1, 2), cell.slots.map { it.period })
        assertEquals(2, cell.parallelCount)
        val lessons = RecoveryConversion.timetable(RecoveryFixtures.preview(doc, result, SchoolDataPeriod(2026, 1))).lessons
        assertEquals(5, lessons.size)
        for (period in 1..2) {
            assertEquals(listOf("架空科目S", "架空科目T"), lessons.filter { it.weekday == 1 && it.period == period }.map { it.names.subject })
        }
        val mismatch = wide.copy(lines = lines + PDFRule(140.0, 100.0, 140.0, 125.0))
        assertEquals(PDFParseError.Stage.gridCell, assertFailsWith<PDFParseError> { build(mismatch) }.stage)
    }

    @Test
    fun mergedParallelLessonPreservesEveryTupleAndTheBlankFirstRoom() {
        val input = body(listOf("仮想X・仮想Y", "試師X・試師Y", "・仮想域Y"))
        val merged = input.copy(lines = input.lines.flatMap {
            if (it.vertical && it.x1 == 140.0) listOf(it.copy(y2 = 80.0), it.copy(y1 = 125.0)) else listOf(it)
        })
        val (doc, result) = RecoveryEngine.recover(listOf(merged), week, hash)
        val cell = doc.cells.single { it.parallelCount == 2 }
        assertEquals(listOf(1, 2), cell.slots.map { it.period })
        assertEquals(setOf("subject", "teacher", "room"), cell.parallelSeparators.keys)
        assertEquals(120, doc.requiredSlots.distinct().size)
        val lessons = RecoveryConversion.timetable(RecoveryFixtures.preview(doc, result, SchoolDataPeriod(2026, 1))).lessons
        assertEquals(5, lessons.size)
        for (period in 1..2) {
            val pair = lessons.filter { it.className == "1_1" && it.weekday == 1 && it.period == period }
            assertEquals(listOf(TimetableLessonNames("仮想X", "試師X"), TimetableLessonNames("仮想Y", "試師Y", "仮想域Y")),
                pair.map { it.names })
        }
        assertEquals(TimetableLessonNames("架空科目甲", "架空教員乙", "架空室丙"), lessons.single { it.weekday == 2 }.names)
    }
}
