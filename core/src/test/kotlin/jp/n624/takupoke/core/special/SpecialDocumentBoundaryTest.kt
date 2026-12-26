package jp.n624.takupoke.core.special

import java.time.LocalDate
import java.time.Instant
import jp.n624.takupoke.core.recovery.recoveryKind
import kotlin.test.assertNull
import kotlin.test.assertNotNull
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.pdf.PDFPageLayout
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.pdf.PDFRule
import jp.n624.takupoke.core.recovery.RecoveryConversion
import jp.n624.takupoke.core.recovery.RecoveryDocumentBuilder
import jp.n624.takupoke.core.recovery.RecoveryDocumentKind
import jp.n624.takupoke.core.recovery.RecoveryEngine
import jp.n624.takupoke.core.recovery.RecoveryException
import jp.n624.takupoke.core.recovery.RecoveryFailure
import jp.n624.takupoke.core.recovery.RecoveryFixtures
import jp.n624.takupoke.core.recovery.RecoveryValidator
import jp.n624.takupoke.core.special.SpecialScheduleFixtures.flexibleExamPage
import jp.n624.takupoke.core.special.SpecialScheduleFixtures.returnPageWithMergedClassHeader
import jp.n624.takupoke.core.special.SpecialScheduleFixtures.returnPageWithSplitCell
import jp.n624.takupoke.core.special.SpecialScheduleKind.exam
import jp.n624.takupoke.core.special.SpecialScheduleKind.examReturn
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory

class SpecialDocumentBoundaryTest {
    private val hash = RecoveryFixtures.digest
    private fun parse(page: PDFPageLayout, kind: SpecialScheduleKind = examReturn) =
        SpecialScheduleParser.parse(listOf(page), kind, hash, "架空.pdf")

    @Test
    fun writtenWeekdayAgreesWithTheCalendarInBothReaders() {
        fun dates(vararg labels: String) = flexibleExamPage(listOf("3-IT"), (1..labels.size).toList(), dateLabels = labels.toList())
        fun separate(label: String) = dates("4月1日").adding(label, 55.0, 182.0, line = 9000, order = 10000)
        val april = listOf("2026-04-01")
        for ((page, days) in listOf(
            dates("4月1日") to april, dates("4月1日(水)") to april, dates("4月1日水曜日") to april, separate("（水）") to april,
            dates("1月5日（火曜）") to listOf("2027-01-05"),
            dates("4月1日(水)", "4月2日(木)", "4月3日(金)") to april + listOf("2026-04-02", "2026-04-03"),
        )) {
            val (document, result) = RecoveryEngine.recover(listOf(page), RecoveryDocumentKind.exam, hash)
            assertEquals(days.size * 6, document.requiredSlots.size)
            val period = SchoolDataPeriod(LocalDate.parse(days.first()))
            val recovered = RecoveryConversion.special(RecoveryFixtures.preview(document, result, period))
            for (read in listOf(parse(page, exam), recovered)) {
                assertEquals(days, read.coveredDates)
                assertEquals(listOf("3_IT"), read.coveredClasses)
                assertEquals((1..6).associateWith { p ->
                    val hour = (7 + p).toString().padStart(2, '0')
                    "$hour:00〜$hour:40"
                }, read.periodTimes)
                assertEquals(days.map {
                    SpecialScheduleLesson(it, "3_IT", 1, 1, 1, "08:00〜08:40", listOf("架空科目甲", "架空教員乙", "架空教室丙"), 1)
                }, read.lessons)
            }
        }
    }

    @Test
    fun conflictingWeekdayRejectsTheWholeTable() {
        for (labels in listOf(
            listOf("4月1日(火)"), listOf("4月1日火曜日"), listOf("1月5日（水曜）"), listOf("4月1日"),
            listOf("4月1日(水)", "4月2日(水)", "4月3日(金)"),
        )) {
            val base = flexibleExamPage(listOf("3-IT"), (1..labels.size).toList(), dateLabels = labels)
            val page = if (labels == listOf("4月1日")) base.adding("（火）", 55.0, 182.0, line = 9000, order = 10000) else base
            assertEquals(PDFParseError.Stage.calendarDates, assertFailsWith<PDFParseError> { parse(page, exam) }.stage)
            assertEquals(PDFParseError.Stage.calendarDates, assertFailsWith<PDFParseError> {
                RecoveryDocumentBuilder.build(listOf(page), RecoveryDocumentKind.exam, hash)
            }.stage)
        }
    }

    @Test
    fun interruptedExamDividerDoesNotInventADoublePeriod() {
        val base = flexibleExamPage(listOf("2-CN"), listOf(1, 2))
        val line = base.lines.single { it.vertical && it.x1 == 130.0 }
        fun split(gap: Double) = base.copy(
            lines = base.lines - line + line.copy(y2 = 192.5 - gap / 2) + line.copy(y1 = 192.5 + gap / 2),
        )
        val expected = parse(base, exam)
        assertEquals(listOf(1, 1), expected.lessons.map { it.period })
        for (gap in listOf(0.5, 2.0, 3.0)) {
            val read = parse(split(gap), exam)
            assertEquals(expected.lessons, read.lessons)
            assertEquals(expected.strictComparisonCoverage, read.strictComparisonCoverage)
        }
        assertFailsWith<PDFParseError> { parse(split(12.0), exam) }
    }

    @Test
    fun gapsAndOverlapsBetweenDaysKeepColumnHeadingsOutsideLessons() {
        val base = returnPageWithMergedClassHeader()
        val line = base.lines.single { it.horizontal && it.y1 == 120.0 }
        val expected = parse(returnPageWithMergedClassHeader(includeHeadings = false)).lessons
        assertEquals(8, expected.size)
        for (end in listOf(458.0, 460.0, 461.0)) {
            val parts = (0..4).map { line.copy(x1 = 140.0 + it * 320, x2 = if (it == 4) 1740.0 else end + it * 320) }
            assertEquals(expected, parse(base.copy(lines = base.lines - line + parts)).lessons)
        }
    }

    private enum class Border { Closed, Open, Both }

    private fun divided(row: Int, below: Boolean, border: Border): PDFPageLayout {
        val base = returnPageWithSplitCell()
        val split = 145.0 + row * 25
        fun move(y: Double) = if (y >= split) y + 25 else y
        val edge = if (below) split - 25 else split + 25
        val lines = base.lines.map { it.copy(y1 = move(it.y1), y2 = move(it.y2)) }.flatMap {
            if (it.horizontal && it.y1 == edge) listOf(it.copy(x2 = 458.0), it.copy(x1 = if (border == Border.Open) 500.0 else 462.0))
            else listOf(it)
        }
        val glyphs = base.glyphs.map {
            val label = below && it.x >= 110 && it.x < 140 && it.y == split - 13
            it.copy(y = if (label) it.y + 25 else move(it.y))
        }
        val divider = PDFRule(110.0, split, if (border == Border.Both) 1740.0 else 180.0, split)
        return base.copy(lines = lines + divider, glyphs = glyphs)
            .adding("架空上段科目", 142.0, split - 20).adding("架空下段科目", 142.0, split + 5)
    }

    @TestFactory
    fun ownershipOfDividedRows() = listOf(13 to false, 13 to true, 16 to false).flatMap { (row, below) ->
        Border.entries.map { border ->
            DynamicTest.dynamicTest("row $row below=$below $border") {
                val original = divided(row, below, border)
                val page = if (border == Border.Both) {
                    // A continuous grade cell still owns both halves. Split it too to leave one row unlabelled.
                    checkAdded(original, if (row == 13) "5_ES" else "AI_2")
                    val split = 145.0 + row * 25
                    original.copy(
                        lines = original.lines + PDFRule(0.0, split, 110.0, split),
                        glyphs = original.glyphs.map {
                            if (below && it.x < 110 && it.y == split - 13) it.copy(y = it.y + 25) else it
                        },
                    )
                } else original
                if (border == Border.Closed) {
                    checkAdded(page, if (row == 13) "5_ES" else "AI_2")
                } else {
                    val error = assertFailsWith<PDFParseError> { parse(page) }
                    assertEquals(PDFParseError.Code.ambiguous, error.code)
                    assertEquals(PDFParseError.Stage.classLabel, error.stage)
                    assertFailsWith<PDFParseError> {
                        RecoveryDocumentBuilder.build(listOf(page), RecoveryDocumentKind.`return`, hash)
                    }
                }
            }
        }
    }

    private fun checkAdded(page: PDFPageLayout, owner: String) {
        val read = parse(page)
        assertEquals(17, read.coveredClasses.size)
        assertEquals((1..8).toSet(), read.periodTimes.keys)
        assertEquals(9, read.lessons.size)
        assertTrue(read.validScopes)
        val (extra, unchanged) = read.lessons.partition { it.subject.endsWith("段科目") }
        assertEquals(parse(returnPageWithSplitCell()).lessons, unchanged)
        assertEquals(listOf("架空上段科目", "架空下段科目").map {
            SpecialScheduleLesson("2026-04-01", owner, 1, 1, 1, "07:00〜07:40", listOf(it), 1)
        }, extra)
    }

    @Test
    fun lastLabelOwnsAllThreeParts() {
        val page = divided(16, false, Border.Closed)
        checkAdded(page.copy(lines = page.lines + PDFRule(110.0, 548.0, 180.0, 548.0)), "AI_2")
    }

    private fun upperOnly() = divided(13, false, Border.Open).withoutGlyphs { it.x >= 142 && it.y == 475.0 }

    @Test
    fun interruptedBoundaryKeepsAJointLessonAndIgnoresOutsideNotes() {
        val page = upperOnly().adding("合", 470.0, 480.0, 4.0).adding("注", 1760.0, 475.0, 4.0)
        val read = parse(page)
        assertEquals(17, read.coveredClasses.size)
        val (added, unchanged) = read.lessons.partition { it.subject in listOf("架空上段科目", "合") }
        assertEquals(parse(returnPageWithSplitCell()).lessons, unchanged)
        assertEquals(listOf("5_ES" to "架空上段科目", "5_ES" to "合", "5_IT" to "合"), added.map { it.className to it.subject })
        assertEquals(listOf("2026-04-01", "2026-04-02", "2026-04-02"), added.map { it.date })
        assertEquals(listOf(1, 1, 1), added.map { it.period })
    }

    @Test
    fun upperLessonSurvivesAnEmptyLowerPart() {
        assertEquals(8, parse(upperOnly()).lessons.size)
    }

    @Test
    fun aPartialJointLessonCannotBeAssignedOnlyToTheLowerClass() {
        val base = upperOnly()
        val page = base.copy(lines = base.lines + PDFRule(460.0, 470.0, 500.0, 470.0))
        for (y in listOf(480.0, 493.0, 505.0)) {
            val error = assertFailsWith<PDFParseError> { parse(page.adding("合", 470.0, y, 4.0)) }
            assertEquals(PDFParseError.Code.ambiguous, error.code)
            assertEquals(PDFParseError.Stage.classLabel, error.stage)
        }
    }

    @Test
    fun remarksBelowOverhangingLinesStayOutsideTheLastClass() {
        val base = returnPageWithSplitCell()
        fun extended(end: Double, rule: Double) = base.copy(
            lines = base.lines.map { if (it.vertical) it.copy(y2 = end) else it } + PDFRule(0.0, rule, 1740.0, rule),
        )
        val expected = parse(base).lessons
        assertEquals(7, expected.size)
        assertEquals(expected, parse(extended(545.5, 740.0)).lessons)
        assertEquals(expected, parse(extended(570.0, 570.0).adding("注", 120.0, 555.0).adding("注", 230.0, 555.0)).lessons)
    }

    @Test
    fun recoveryNeedsBothEdgeRowsAndCompleteClassBorders() {
        val page = flexibleExamPage(listOf("2-CN"), listOf(1, 2, 3))
        for (y in listOf(170.0, 260.0)) {
            val missing = page.withoutGlyphs { it.cy > y && it.cy < y + 45 }
            assertFailsWith<PDFParseError> { RecoveryDocumentBuilder.build(listOf(missing), RecoveryDocumentKind.exam, hash) }
        }
        val original = RecoveryFixtures.pages("return-merged").single()
        val raised = original.copy(glyphs = original.glyphs.map { if (it.cy == 102.0 && it.x >= 140) it.copy(y = it.y + 16) else it })
        val (doc, result) = RecoveryEngine.recover(listOf(raised), examReturn.recoveryKind, hash)
        assertEquals(680, doc.requiredSlots.distinct().size)
        assertEquals(17, doc.classes.size)
        assertEquals(120.0, doc.cells.single { cell -> cell.slots.any {
            it.day == "2026-04-01" && it.className == "1_1" && it.period == 1
        } }.box.y)
        val preview = RecoveryFixtures.preview(doc, result, SchoolDataPeriod(2026, 1))
        assertEquals(5, RecoveryConversion.special(preview).lessons.size)
        for (lines in listOf(original.lines + PDFRule(120.0, 140.0, 130.0, 140.0),
            original.lines.filterNot { it.vertical && it.x1 == 110.0 })) {
            assertFailsWith<PDFParseError> {
                RecoveryDocumentBuilder.build(listOf(original.copy(lines = lines)), examReturn.recoveryKind, hash)
            }
        }
    }

    @Test
    fun everyPageMustSupportTheIndependentContinuousClock() {
        val times = listOf("8:10~8:55", "9:20~10:00", "10:15~10:55", "11:50~12:35", "13:20~14:05", "14:20~15:05")
        val pages = SpecialScheduleFixtures.examPages(times = times, separateContinuousExam = true)
        val strict = SpecialScheduleParser.parse(pages, exam, hash, "架空.pdf")
        val (doc, result) = RecoveryEngine.recover(pages, exam.recoveryKind, hash)
        val keys = (1..5).map { "2026-04-0$it:2-3" }
        assertEquals(keys.toSet(), doc.explicitSpanTimeKeys?.toSet())
        for (key in keys) {
            assertEquals("09:20〜10:40", doc.spanTimes[key])
            assertEquals(5, doc.clockReplicas[key]?.size)
        }
        assertEquals(510, doc.cells.size)
        assertTrue(doc.cells.all { it.slots.size == 1 })
        val term = SchoolDataPeriod(2026, 1)
        val analysis = RecoveryConversion.special(RecoveryFixtures.preview(doc, result, term))
        assertEquals(86, analysis.lessons.size)
        assertEquals(mapOf("2-3" to "09:20〜10:40"), analysis.consecutiveTimes)
        val key = keys.first()
        val replicas = doc.clockReplicas.getValue(key)
        val missing = replicas.last().page
        val absent = doc.sources.filter { it.page == missing }.map { it.id }.toSet()
        val incomplete = doc.copy(
            clockReplicas = doc.clockReplicas + (key to replicas.dropLast(1)),
            clockEvidence = doc.clockEvidence + (key to doc.clockEvidence.getValue(key).filterNot { it in absent }),
        )
        assertTrue("explicitSpanBinding" in RecoveryValidator.validate(incomplete, result).errors)
        assertTrue("clockScope" in RecoveryValidator.validate(doc.copy(explicitSpanTimeKeys = null), result).errors)
        val removed = pages.map { page -> page.withoutGlyphs { it.x >= 300 && it.y == 470.0 } }
        val prior = RecoveryDocumentBuilder.build(removed, exam.recoveryKind, hash)
        assertTrue(assertNotNull(prior.explicitSpanTimeKeys).isEmpty())
        val legacy = prior.copy(explicitSpanTimeKeys = null)
        val saved = RecoveryConversion.special(RecoveryFixtures.preview(legacy, RecoveryEngine.run(legacy), term))
        val updated = assertNotNull(RecoveryConversion.updatingExamClocks(saved, strict))
        assertEquals(86, saved.lessons.size)
        assertEquals((1..6).toSet(), saved.periodTimes.keys)
        assertEquals(listOf(2, 3), saved.lessons.filter { it.className == "1_1" && it.date == "2026-04-01" }.map { it.period })
        assertEquals("09:20〜10:40", updated.independentContinuousClock("2026-04-01", "1_1", 2..3, null))
        assertEquals(saved.lessons, updated.lessons)
        assertEquals(saved.recovery, updated.recovery)
        assertNull(updated.consecutiveTimes)
        assertEquals(strict.consecutiveTimes, updated.recoveredExamClockEvidence?.times)
        assertEquals(updated, RecoveryConversion.recertifiedSpecial(updated, hash))
        for (other in listOf(strict.copy(sourceDigest = "other"), strict.copy(scopes = null),
            strict.copy(schoolYear = 2027), strict.copy(coveredDates = strict.coveredDates.drop(1)),
            strict.copy(periodTimes = strict.periodTimes - 1), strict.copy(consecutiveTimes = null))) {
            assertNull(RecoveryConversion.updatingExamClocks(saved, other))
        }
    }

    @Test
    fun renamedSelectionsRetainAcceptanceOnlyForTheSameStoredBytes() {
        for ((kind, id) in listOf(exam to "exam-pages", examReturn to "return-merged")) {
            val (doc, result) = RecoveryFixtures.read(id)
            val preview = RecoveryFixtures.preview(doc, result, SchoolDataPeriod(2026, 1))
            val renamed = SpecialScheduleSource(kind, "架空改.pdf", preview.source.storedName, 10, hash, Instant.EPOCH)
            val accepted = RecoveryConversion.special(preview, renamed, Instant.EPOCH)
            assertEquals(renamed.originalName, accepted.sourceName)
            assertEquals(if (kind == exam) 4 else 5, accepted.lessons.size)
            assertEquals(doc, accepted.recovery?.document)
            assertEquals(result, accepted.recovery?.result)
            val legacy = accepted.copy(version = accepted.version - 1)
            assertEquals(accepted, RecoveryConversion.recertifiedSpecial(accepted, hash))
            assertNull(RecoveryConversion.recertifiedSpecial(legacy, hash))
            assertEquals(accepted, RecoveryConversion.projectedSpecial(legacy, hash))
            assertNull(RecoveryConversion.projectedSpecial(legacy.copy(lessons = legacy.lessons.drop(1)), hash))
            assertNull(RecoveryConversion.recertifiedSpecial(legacy.copy(lessons = legacy.lessons.drop(1)), hash))
            for (other in listOf(renamed.copy(storedName = "new"), renamed.copy(digest = "other"))) {
                assertEquals(PDFParseError.Code.storage, assertFailsWith<PDFParseError> {
                    RecoveryConversion.special(preview, other)
                }.code)
            }
        }
    }

    @Test
    fun foldedSpecialLabelsPreserveTheWholeTableAndTheMarkedDepartment() {
        for (kind in SpecialScheduleKind.entries) {
            val testing = kind == exam
            val base = if (testing) SpecialScheduleFixtures.examPages() else RecoveryFixtures.pages("return-merged")
            val left = 140.0
            val top = if (testing) 110.0 else 120.0
            val first = base.first()
                .adding("科目:", left + 1, top + 2, 1.0, 2.0)
                .adding("架空科目Z", left + 14, top + 2, 1.0, 2.0)
                .adding("担当教", left + 1, top + 8, 1.0, 2.0)
                .adding("架空教員Y", left + 14, top + 11, 1.0, 2.0)
                .adding("員:", left + 1, top + 14, 1.0, 2.0)
                .adding("教室:", left + 1, top + 20, 1.0, 2.0)
                .adding("架空室X", left + 14, top + 20, 1.0, 2.0)
            val (doc, result) = RecoveryEngine.recover(listOf(first) + base.drop(1), kind.recoveryKind, hash)
            assertEquals(17, doc.classes.size)
            assertEquals(5, doc.days.size)
            assertEquals(17 * 5 * kind.periodCount, doc.requiredSlots.distinct().size)
            val term = SchoolDataPeriod(2026, 1)
            val read = RecoveryConversion.special(RecoveryFixtures.preview(doc, result, term))
            assertEquals(if (testing) 86 else 6, read.lessons.size)
            assertEquals(listOf("架空科目Z", "架空教員Y", "架空室X"), read.lessons.single { it.subject == "架空科目Z" }.lines)

            val marked = base.first().let { page ->
                page.copy(glyphs = page.glyphs.map {
                    if (it.x == (if (testing) 106.0 else 302.0) && it.y == (if (testing) 126.0 else 123.0)) {
                        it.copy(text = it.text + "（CN）")
                    } else it
                })
            }
            val pages = listOf(marked) + base.drop(1)
            val strict = SpecialScheduleParser.parse(pages, kind, hash, "架空.pdf")
            val (source, answer) = RecoveryEngine.recover(pages, kind.recoveryKind, hash)
            val formal = RecoveryConversion.special(RecoveryFixtures.preview(source, answer, term))
            assertEquals(source, formal.recovery?.document)
            assertEquals(answer, formal.recovery?.result)
            for (analysis in listOf(strict, formal)) {
                assertEquals(if (testing) 85 else 5, analysis.lessons.size)
                val moved = analysis.lessons.filter { "CN" in it.subject }
                assertEquals(if (testing) listOf(1) else listOf(5, 6), moved.map { it.period })
                assertTrue(moved.all { it.className == "1_CN" && it.sourceClassName == "1_1" })
            }
        }
    }

    @Test
    fun ordinaryReturnDatesMustAllBeInsideThePrintedRange() {
        val valid = parse(returnPageWithSplitCell(listOf(1, 2, 4, 3, 5)))
        assertEquals((1..5).map { "2026-04-0$it" }, valid.coveredDates)
        assertEquals(7, valid.lessons.size)
        for (days in listOf(listOf(1, 2, 3, 6, 5), listOf(3, 4, 2, 5, 6))) {
            assertFailsWith<PDFParseError> { parse(returnPageWithSplitCell(days)) }
        }
    }

    /** Complete cells of each height establish the positions of missing teacher and room fields. */
    private fun calibratedReturnPage(): PDFPageLayout {
        val page = returnPageWithSplitCell()
        return page.copy(lines = page.lines + PDFRule(260.0, 332.5, 300.0, 332.5))
            .adding("架空基準科目H", 262.0, 322.0)
            .adding("架空基準教員H", 262.0, 327.0)
            .adding("架空基準教室H", 262.0, 331.4, height = 0.8)
            .adding("架空基準科目I", 262.0, 335.0)
            .adding("架空基準教員I", 262.0, 340.0)
            .adding("架空基準教室I", 262.0, 344.0, height = 0.6)
            .adding("架空基準教員J", 502.0, 327.0)
            .adding("架空基準教室J", 502.0, 337.0)
            .adding("架空基準科目K", 382.0, 130.0)
            .adding("架空基準教員K", 382.0, 136.0)
            .adding("架空基準教室K", 382.0, 141.0)
    }

    @Test
    fun returnRowsWithoutRoleReferencesRemainUnresolved() {
        val failure = assertFailsWith<RecoveryException> {
            RecoveryEngine.recover(listOf(returnPageWithSplitCell()), examReturn.recoveryKind, hash)
        }
        assertEquals(RecoveryFailure.RolesUnresolved, failure.failure)
    }

    @Test
    fun specialConversionRetainsBlanksAndSpansButRequiresAllThreeHeaders() {
        val term = SchoolDataPeriod(2026, 1)
        for (kind in SpecialScheduleKind.entries) {
            val pages = if (kind == exam) SpecialScheduleFixtures.examPages(mergedFirstTwo = true) else listOf(calibratedReturnPage())
            val (doc, result) = RecoveryEngine.recover(pages, kind.recoveryKind, hash)
            val read = RecoveryConversion.special(RecoveryFixtures.preview(doc, result, term))
            assertEquals(17 * 5 * kind.periodCount, doc.requiredSlots.distinct().size)
            assertEquals((1..kind.periodCount).toSet(), read.periodTimes.keys)
            val first = "2026-04-01"
            val second = "2026-04-02"
            if (kind == exam) {
                assertEquals(86, read.lessons.size)
                val merged = read.lessons.filter { it.className == "1_1" && it.date == first }
                assertEquals(listOf(1, 2), merged.map { it.period })
                assertTrue(merged.all { it.spanStart == 1 && it.spanEnd == 2 && it.timeRange == "08:50〜10:20" })
                assertEquals(List(2) { listOf("架空科目A", "架空教員A", "架空教室A") }, merged.map { it.lines })
                assertEquals(listOf("架空科目A", "", ""), read.lessons.single { it.className == "1_2" && it.date == first }.lines)
            } else {
                assertEquals(10, read.lessons.size)
                val (reference, original) = read.lessons.partition { it.subject.startsWith("架空基準") }
                assertEquals(7, original.size)
                assertEquals(listOf("H", "I", "K").map { name ->
                    val split = name != "K"
                    val period = if (split) 4 else 7
                    SpecialScheduleLesson(first, if (split) "3_IT" else "1_1", period, period, period,
                        if (split) "09:30〜10:10" else "12:00〜12:40",
                        listOf("架空基準科目$name", "架空基準教員$name", "架空基準教室$name"), 1)
                }, reference.sortedBy { it.subject })
                assertEquals(listOf("架空科目C", "架空基準教員J", "架空基準教室J"), original.single { it.subject == "架空科目C" }.lines)
                assertEquals(listOf(5, 6), original.filter { it.subject == "架空科目D" }.map { it.period })
                val parallel = read.lessons.filter { it.className == "3_IT" && it.date == first && it.period == 3 }
                assertEquals(listOf("A", "B").map { listOf("架空科目$it", "架空教員$it", "") }, parallel.map { it.lines })
                val merged = read.lessons.filter { it.className == "1_1" && it.date == second }
                assertEquals(listOf(5, 6), merged.map { it.period })
                assertTrue(merged.all { it.spanStart == 5 && it.spanEnd == 6 && it.timeRange == "12:50〜14:20" })
                assertEquals(List(2) { listOf("架空科目E", "", "") }, merged.map { it.lines })
                assertEquals(true, doc.clockBindings["$second:5-6"]?.derivedSpan)
                val legacy = read.copy(version = 38)
                assertEquals(read, RecoveryConversion.projectedSpecial(legacy, hash))
                assertNull(RecoveryConversion.recertifiedSpecial(legacy, hash))
                assertFailsWith<PDFParseError> {
                    RecoveryConversion.special(RecoveryFixtures.preview(doc.copy(normalTimeNoteEvidence = emptyList()), result, term))
                }
            }
            val cell = doc.cells.first { !it.confirmedEmpty }
            val slot = cell.slots.first()
            for (foreign in listOf(true, false)) {
                fun ids(map: Map<String, List<String>>, except: String) =
                    if (foreign) map.entries.first { it.key != except }.value else emptyList()
                for (bad in listOf(cell.copy(classHeaderIds = ids(doc.classEvidence, slot.className)),
                    cell.copy(dayHeaderIds = ids(doc.dayEvidence, slot.day)),
                    cell.copy(periodHeaderIds = ids(doc.periodEvidence, slot.period.toString())))) {
                    val changed = doc.copy(cells = doc.cells.map { if (it.id == bad.id) bad else it })
                    assertFailsWith<PDFParseError> { RecoveryConversion.special(RecoveryFixtures.preview(changed, result, term)) }
                }
            }
        }
    }
}
