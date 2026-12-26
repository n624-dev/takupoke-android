package jp.n624.takupoke.core.recovery

import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.pdf.PDF239SchoolParser
import jp.n624.takupoke.core.pdf.PDFBox
import jp.n624.takupoke.core.pdf.PDFGlyph
import jp.n624.takupoke.core.pdf.PDFLesson
import jp.n624.takupoke.core.pdf.PDFPageLayout
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.pdf.PDFRule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WeeklyGeometryTest {
    private val kind = RecoveryDocumentKind.timetable
    private val hash = RecoveryFixtures.digest

    private fun lesson(name: String, x: Double, y: Double) = listOf(name, "担当", "教室").mapIndexed { index, text ->
        PDFGlyph(text, x, y + 5 * index, 12.0, 3.0)
    }

    private fun page(): PDFPageLayout {
        val base = RecoveryFixtures.pages("week-plain").single()
        val labels = listOf(
            PDFGlyph("2", 25.0, 150.0, 4.0, 4.0),
            PDFGlyph("CN", 70.0, 128.0, 8.0, 4.0),
            PDFGlyph("ES", 70.0, 188.0, 8.0, 4.0),
        )
        val rules = base.lines.filter { it.y1 <= 80.0 }.map {
            if (it.vertical) it.copy(y2 = 220.0) else it
        }
        return base.copy(
            glyphs = base.glyphs.filter { it.cy < 80 } + labels,
            lines = rules + PDFRule(60.0, 160.0, 1700.0, 160.0) + PDFRule(0.0, 220.0, 1700.0, 220.0),
        )
    }

    private fun checkBoth(page: PDFPageLayout, expected: List<String>): RecoveryDocument {
        fun checkLessons(lessons: List<PDFLesson>) {
            assertEquals(expected.sorted(), lessons.map { "${it.className} ${it.weekday} ${it.period} ${it.names.subject}" }.sorted())
            for (lesson in lessons) assertEquals("${lesson.names.subject}\n担当\n教室", lesson.sourceText)
        }
        checkLessons(PDF239SchoolParser.timetable(page).first)
        val (document, result) = RecoveryEngine.recover(listOf(page), kind, hash)
        assertTrue(RecoveryValidator.validate(document, result).canAdopt)
        assertEquals(80, document.requiredSlots.size)
        assertEquals(document.requiredSlots.toSet(), document.cells.flatMap { it.slots }.toSet())
        val preview = RecoveryFixtures.preview(document, result, SchoolDataPeriod(2026, 1))
        checkLessons(RecoveryConversion.timetable(preview).lessons)
        val notes = document.annotations.flatMap { it.sourceIds }.toSet()
        assertFalse(document.sources.any { it.id in notes && it.text in listOf("担当", "教室") })
        return document
    }

    @Test
    fun majorityThirdDividersKeepJointLessonsOnEitherSideOfTheClassBoundary() {
        val base = page()
        for (above in listOf(true, false)) for (count in listOf(21, 39)) {
            val end = 100.0 + count * 40
            val divider = if (above) 180.0 else 140.0
            val rules = base.lines.filterNot { it.y1 == 160.0 } + listOf(
                PDFRule(60.0, 100.0, 1700.0, 100.0),
                PDFRule(60.0, 160.0, 100.0, 160.0),
                PDFRule(end, 160.0, 1700.0, 160.0),
                PDFRule(100.0, divider, end, divider),
            )
            val glyphs = base.glyphs + lesson("数学", 110.0, 110.0) + lesson("英語", 110.0, 190.0) +
                lesson("音楽", 1670.0, 133.0) + lesson("美術", 1670.0, 170.0)
            val separate = listOf("2_CN 1 1 数学", "2_ES 1 1 英語", "2_CN 5 8 音楽", "2_ES 5 8 美術")
            val joint = if (above) "2_ES 1 1 数学" else "2_CN 1 1 英語"
            checkBoth(base.copy(lines = rules, glyphs = glyphs), separate + joint)
        }
    }

    @Test
    fun thirdsInNeighbouringPeriodsKeepTheJointCellAndTheOtherTwoParts() {
        val base = page()
        for (above in listOf(true, false)) {
            val first = if (above) 180.0 else 140.0
            val second = if (above) 200.0 else 120.0
            val rules = base.lines.filterNot { it.y1 == 160.0 } + listOf(
                PDFRule(60.0, 100.0, 1700.0, 100.0),
                PDFRule(60.0, 160.0, 100.0, 160.0),
                PDFRule(140.0, 160.0, 1700.0, 160.0),
                PDFRule(100.0, first, 980.0, first),
                PDFRule(100.0, second, 980.0, second),
            )
            val split = if (above) "2_ES" else "2_CN"
            val top = if (above) 183.0 else 103.0
            val glyphs = base.glyphs + lesson("数学", 110.0, if (above) 110.0 else 190.0) +
                lesson("英語", 110.0, top) + lesson("美術", 110.0, top + 20.0) +
                lesson("音楽", 150.0, if (above) 163.0 else 143.0)
            val document = checkBoth(
                base.copy(lines = rules, glyphs = glyphs),
                listOf("2_CN 1 1 数学", "2_ES 1 1 数学", "$split 1 1 英語", "$split 1 1 美術", "$split 1 2 音楽"),
            )
            val source = document.sources.single { it.text == "数学" }
            assertEquals(2, document.cells.single { source.id in it.sourceIds }.slots.size)
        }
    }

    @Test
    fun majorityDividersDoNotExtendSmallSpilloversOrCrossIntactBoundaries() {
        val base = page()
        for (divider in listOf(152.0, 168.0, 140.0, 180.0)) {
            val intact = divider == 140.0 || divider == 180.0
            val rules = if (intact) base.lines else base.lines.filterNot { it.y1 == 160.0 } +
                PDFRule(60.0, 160.0, 100.0, 160.0) + PDFRule(1300.0, 160.0, 1700.0, 160.0)
            checkBoth(
                base.copy(
                    lines = rules + PDFRule(60.0, 100.0, 1700.0, 100.0) + PDFRule(100.0, divider, 1300.0, divider),
                    glyphs = base.glyphs + lesson("数学", 110.0, 110.0) + lesson("英語", 110.0, 190.0),
                ),
                listOf("2_CN 1 1 数学", "2_ES 1 1 英語"),
            )
        }
    }

    @Test
    fun ruledFootersStayOutsideSplitJointLessonsInBothReaders() {
        val base = page()
        val split = base.lines.filterNot { it.horizontal && it.y1 == 160.0 } + listOf(
            PDFRule(60.0, 160.0, 140.0, 160.0), PDFRule(180.0, 160.0, 1700.0, 160.0),
            PDFRule(140.0, 190.0, 180.0, 190.0),
        )
        for (width in listOf(320, 40)) for (continuous in listOf(true, false)) {
            val edges = (100..1700 step width).map { it.toDouble() }
            val lines = if (continuous) split.map {
                if (it.vertical && it.x1 in edges) it.copy(y2 = 260.0) else it
            } else split + edges.map { PDFRule(it, 220.0, it, 260.0) }
            val input = base.copy(
                lines = lines + PDFRule(100.0, 260.0, 1700.0, 260.0),
                glyphs = base.glyphs + lesson("数学", 150.0, 135.0) + lesson("英語", 150.0, 195.0) +
                    PDFGlyph("計6時間", 150.0, 235.0, 16.0, 4.0),
            )
            val doc = checkBoth(input, listOf("2_CN 1 2 数学", "2_ES 1 2 数学", "2_ES 1 2 英語"))
            val note = doc.sources.single { it.text == "計6時間" }
            assertTrue(doc.annotations.any { note.id in it.sourceIds })
        }
    }

    @Test
    fun upperLessonsSurviveCompleteAndPartialFirstRowDividers() {
        val base = page()
        for (end in listOf(140.0, 1700.0)) {
            val input = base.copy(
                lines = base.lines + PDFRule(100.0, 100.0, 1700.0, 100.0) + PDFRule(100.0, 120.0, end, 120.0),
                glyphs = base.glyphs + PDFGlyph("1コマ", 110.0, 86.0, 16.0, 4.0) + PDFGlyph("1コマ目", 430.0, 86.0, 18.0, 4.0) +
                    lesson("数学", 110.0, 103.0) + lesson("英語", 110.0, 132.0) + lesson("美術", 150.0, 103.0),
            )
            checkBoth(input, listOf("2_CN 1 1 数学", "2_CN 1 1 英語", "2_CN 1 2 美術"))
        }
    }

    @Test
    fun backgroundAndMarginPaintLeaveEveryPeriodIntactButUnexplainedInkCannotProveABlank() {
        val base = page()
        val clean = base.copy(
            glyphs = base.glyphs + lesson("数学", 110.0, 110.0),
            inkAreas = listOf(PDFBox(0.0, 0.0, base.width, base.height), PDFBox(100.0, 225.0, 130.0, 235.0)),
        )
        val doc = checkBoth(clean, listOf("2_CN 1 1 数学"))
        assertEquals(79, doc.cells.count { it.confirmedEmpty })
        for (ink in listOf(PDFBox(145.0, 90.0, 161.0, 108.0), PDFBox(1680.0, 185.0, 1695.0, 215.0))) {
            val marked = clean.copy(inkAreas = clean.inkAreas + ink)
            val error = assertFailsWith<PDFParseError> { RecoveryEngine.recover(listOf(marked), kind, hash) }
            assertEquals(PDFParseError.Code.unsupported, error.code)
            assertEquals(PDFParseError.Stage.paintVisibility, error.stage)
        }
    }

    @Test
    fun aSinglePeriodCaptionNeedsASharedRuleAndCannotHideALesson() {
        val base = page()
        val upper = lesson("英語", 110.0, 103.0)
        val lower = lesson("美術", 110.0, 133.0)
        val caption = PDFGlyph("授業時限", 110.0, 85.0, 18.0, 4.0)
        val input = base.copy(
            lines = base.lines + PDFRule(140.0, 98.0, 1700.0, 98.0) + PDFRule(100.0, 123.0, 140.0, 123.0),
            glyphs = base.glyphs + caption + upper + lower,
        )
        val expected = listOf("2_CN 1 1 英語", "2_CN 1 1 美術")
        checkBoth(input, expected)
        val full = input.lines + PDFRule(100.0, 98.0, 140.0, 98.0)
        val extra = lesson("数学", 150.0, 82.0)
        checkBoth(input.copy(lines = full, glyphs = base.glyphs + extra + upper + lower), expected + "2_CN 1 2 数学")
    }

    @Test
    fun aLessonAboveAFullDividerIsNotAnAnnotation() {
        val base = page()
        val input = base.copy(
            lines = base.lines + PDFRule(100.0, 120.0, 1700.0, 120.0),
            glyphs = base.glyphs + lesson("数学", 110.0, 90.0) + lesson("英語", 110.0, 132.0),
        )
        checkBoth(input, listOf("2_CN 1 1 数学", "2_CN 1 1 英語"))
    }

    @Test
    fun aMissingHeadingSegmentDoesNotUseTheLaterLessonDivider() {
        val base = page()
        val input = base.copy(
            lines = base.lines + PDFRule(100.0, 100.0, 117.0, 100.0) + PDFRule(122.0, 101.0, 1700.0, 101.0) +
                PDFRule(100.0, 120.0, 1700.0, 120.0),
            glyphs = base.glyphs + PDFGlyph("1コマ", 110.0, 86.0, 16.0, 4.0) + PDFGlyph("1コマ目", 430.0, 86.0, 18.0, 4.0) +
                lesson("数学", 110.0, 103.0) + lesson("英語", 110.0, 132.0),
        )
        checkBoth(input, listOf("2_CN 1 1 数学", "2_CN 1 1 英語"))
    }

    @Test
    fun shortLabelDoesNotCutOffConnectedSubdivisions() {
        val base = page()
        val input = base.copy(
            lines = base.lines.map {
                when {
                    it.horizontal && it.y1 == 220.0 -> it.copy(x2 = 100.0)
                    it.vertical && it.x1 >= 100.0 -> it.copy(y2 = 240.0)
                    else -> it
                }
            } + PDFRule(100.0, 240.0, 1700.0, 240.0) + PDFRule(140.0, 222.0, 180.0, 222.0),
            glyphs = base.glyphs + lesson("数学", 150.0, 192.0) + lesson("英語", 150.0, 225.0),
        )
        checkBoth(input, listOf("2_ES 1 2 数学", "2_ES 1 2 英語"))
    }

    @Test
    fun sharedPrintIsClaimedOnceAndSmallSpilloverIsExcluded() {
        val base = page()
        for (top in listOf(140.0, 152.0)) {
            val input = base.copy(
                lines = base.lines.filterNot { it.y1 == 160.0 } + PDFRule(60.0, 100.0, 1700.0, 100.0) +
                    PDFRule(60.0, 160.0, 140.0, 160.0) +
                    PDFRule(180.0, 160.0, 1700.0, 160.0) + PDFRule(140.0, top, 180.0, top),
                glyphs = base.glyphs + lesson("数学", 150.0, 106.0) + lesson("体育", 150.0, 176.0),
            )
            val shared = top == 140.0
            val expected = listOf("2_CN 1 2 数学", "2_ES 1 2 体育") + if (shared) listOf("2_CN 1 2 体育") else emptyList()
            val document = checkBoth(input, expected)
            val source = document.sources.single { it.text == "体育" }
            val claim = document.cells.single { source.id in it.sourceIds }
            assertEquals(if (shared) 2 else 1, claim.slots.size)
            if (shared) {
                val result = RecoveryEngine.run(document)
                val damaged = document.copy(cells = document.cells.map { if (it == claim) it.copy(sharedSpans = emptyList()) else it })
                assertFalse(RecoveryValidator.validate(damaged, result).canAdopt)
                assertEquals(2, snapshot(document, result).entries.getValue(RecoveryManualComparison.Slot("2_CN", "1", 2)).size)
            }
            val duplicate = input.copy(glyphs = input.glyphs + input.glyphs.last())
            assertFailsWith<PDFParseError> { RecoveryEngine.recover(listOf(duplicate), kind, hash) }
        }
    }

    @Test
    fun matchingHolesInBothRulesDoNotAttachTheNoteToOnePeriod() {
        val base = page()
        for (x in listOf(119.5, 759.5, 1679.5)) {
            val lines = base.lines.map {
                when {
                    it.vertical && it.x1 > 100 && it.x1 < 1700 -> it.copy(y2 = 160.0)
                    it.horizontal && it.y1 == 220.0 -> it.copy(x2 = 100.0, y1 = 240.0, y2 = 240.0)
                    it.vertical && it.x1 <= 100 -> it.copy(y2 = 240.0)
                    else -> it
                }
            }
            val broken = listOf(220.0, 222.0).flatMap { y ->
                listOf(PDFRule(100.0, y, x - 2, y), PDFRule(x + 2, y, 1700.0, y))
            }
            val input = base.copy(
                lines = lines + broken + PDFRule(100.0, 240.0, 1700.0, 240.0) +
                    listOf(100.0, 1700.0).map { PDFRule(it, 222.0, it, 240.0) },
                glyphs = base.glyphs + lesson("行事", 800.0, 188.0) + PDFGlyph("注意", x - 6, 227.0, 12.0, 4.0),
            )
            val doc = checkBoth(input, (1..5).flatMap { day -> (1..8).map { "2_ES $day $it 行事" } })
            val note = doc.sources.single { it.text == "注意" }
            assertTrue(doc.annotations.any { note.id in it.sourceIds })
        }
    }
}
