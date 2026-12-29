package jp.n624.takupoke.core.special

import java.time.LocalDate
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.pdf.PDF239DisplayTransform
import jp.n624.takupoke.core.pdf.PDF239Grid
import jp.n624.takupoke.core.pdf.PDF239PathReader
import jp.n624.takupoke.core.pdf.PDFBox
import jp.n624.takupoke.core.pdf.PDFClassAssignment
import jp.n624.takupoke.core.pdf.PDFGlyph
import jp.n624.takupoke.core.pdf.PDFPageLayout
import jp.n624.takupoke.core.pdf.PDFParseAttempt
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.pdf.PDFParseError.Branch
import jp.n624.takupoke.core.pdf.PDFParseError.Code
import jp.n624.takupoke.core.pdf.PDFParseError.Stage
import jp.n624.takupoke.core.pdf.PDFRule
import jp.n624.takupoke.core.recovery.RecoveryConversion
import jp.n624.takupoke.core.recovery.RecoveryDocumentBuilder
import jp.n624.takupoke.core.recovery.RecoveryDocumentKind
import jp.n624.takupoke.core.recovery.RecoveryEngine
import jp.n624.takupoke.core.recovery.RecoveryFixtures
import jp.n624.takupoke.core.recovery.RecoveryManualComparison
import jp.n624.takupoke.core.recovery.RecoverySheet
import jp.n624.takupoke.core.recovery.recoveryKind
import jp.n624.takupoke.core.special.SpecialScheduleFixtures.examPage
import jp.n624.takupoke.core.special.SpecialScheduleFixtures.examPages
import jp.n624.takupoke.core.special.SpecialScheduleFixtures.flexibleExamPage
import jp.n624.takupoke.core.special.SpecialScheduleFixtures.returnPageWithColumnHeadings
import jp.n624.takupoke.core.special.SpecialScheduleFixtures.returnPageWithMergedClassHeader
import jp.n624.takupoke.core.special.SpecialScheduleFixtures.returnPageWithSplitCell
import jp.n624.takupoke.core.special.SpecialScheduleFixtures.returnPageWithPairedHeadings
import jp.n624.takupoke.core.special.SpecialScheduleFixtures.returnPageWithUnevenGradeBands
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class SpecialScheduleTest {
    private val exam = SpecialScheduleKind.exam
    private val examReturn = SpecialScheduleKind.examReturn

    private fun parse(pages: List<PDFPageLayout>, kind: SpecialScheduleKind = exam) =
        SpecialScheduleParser.parse(pages, kind, digest = "fictional", name = "fictional.pdf")

    private fun parse(page: PDFPageLayout, kind: SpecialScheduleKind = exam) = parse(listOf(page), kind)

    @Test
    fun bothSpecialTimetablesKeepNotesAndAcceptOldAnalyses() {
        for ((kind, pages) in listOf(exam to examPages(), examReturn to listOf(returnPageWithSplitCell()))) {
            val original = parse(pages, kind)
            val last = pages.last()
            val noted = parse(pages.dropLast(1) + last.adding("* 架A:架空別室(別棟)", 20.0, last.height - 6), kind)
            assertEquals(original.lessons, noted.lessons)
            assertEquals("架空別室（別棟）", noted.legend?.rooms?.single()?.fullName)
            val json = jp.n624.takupoke.core.common.storageJson
            assertEquals(noted, json.decodeFromString<SpecialScheduleAnalysis>(json.encodeToString(noted)))
            val legacy = original.copy(version = 43, legend = null)
            assertEquals(legacy, json.decodeFromString<SpecialScheduleAnalysis>(json.encodeToString(legacy)))
            assertTrue(noted.version > legacy.version)
        }
    }

    @Test
    fun anExamKeepsRoomNotesWithoutAStar() {
        val pages = examPages()
        val original = parse(pages)
        fun noted(first: String, last: String, kind: SpecialScheduleKind = exam): SpecialScheduleAnalysis {
            val all = if (kind == exam) pages else listOf(returnPageWithSplitCell())
            val added = all.toMutableList()
            added[0] = added[0].adding(first, 20.0, added[0].height - 6)
            added[added.lastIndex] = added.last().adding(last, 20.0, added.last().height - 16)
            return parse(added, kind)
        }
        val found = noted("架A：架空教室A(架空棟1階)", "(甲)：架空講義室（架空棟2階）/架A:架空教室A（架空棟1階）")
        assertEquals(original.lessons, found.lessons)
        assertEquals(original.periodTimes, found.periodTimes)
        assertEquals(listOf("架A" to "架空教室A（架空棟1階）", "(甲)" to "架空講義室（架空棟2階）"), found.legend?.rooms?.map { it.alias to it.fullName })
        for (text in listOf("架空の科目は架空教室で行います。", "架A：架空教室A", "連絡/架A：架空教室A(架空棟1階)", "架A(架空棟1階)")) {
            assertNull(noted(text, text).legend, text)
        }
        // The other timetables mark their notes with a star.
        val note = "架A：架空教室A(架空棟1階)"
        assertNull(noted(note, note, examReturn).legend)
    }

    @Test
    fun remarksNameTheRoomOfADepartmentsExam() {
        fun rooms(text: String, vararg subjects: String, date: String = "2026-04-02"): List<String?> =
            ExamRoomNotes(ExamRoomNotes.parse(text)).let { notes -> subjects.map { notes.room(date, it) } }
        val each = "1年全学科 ４月２日（木）の架空基礎の試験会場は、CNが１年１組、ESが１年２組、ITが１年３組です。"
        assertEquals(listOf("1年1組", "1年2組", "1年3組", null, null),
            rooms(each, "架空基礎CN", "架空基礎ES", "架空基礎（IT）", "架空基礎", "架空応用ES"))
        assertEquals(listOf<String?>(null), rooms(each, "架空基礎ES", date = "2026-04-01"))
        val only = "４月２日（木）の架空演習ITの試験は、１年３組教室で"
        assertEquals(listOf("1年3組", null), rooms("1年架空学科 ${only}架空学科のみ実施します。", "架空演習IT", "架空演習ES"))
        // Another wording, or two different rooms, tells nothing.
        for (text in listOf("${only}実施しません。", "４月２日（木）の架空演習ITの試験は、１年３組教室または１年２組教室で実施します。",
            "${only}実施します。４月２日（木）の架空演習ITの試験は、１年２組教室で実施します。")) {
            assertEquals(listOf<String?>(null), rooms(text, "架空演習IT"), text)
        }
    }

    @Test
    fun aRoomInTheRemarksFillsOnlyABlankCell() {
        fun page(remarks: Boolean, cellRoom: Boolean = false): PDFPageLayout {
            var page = flexibleExamPage(listOf("1-1", "1-2"), listOf(1, 2)).withoutGlyphs { it.y > 176 && it.y < 260 && it.x > 90 }
            var line = 1000
            fun write(text: String, x: Double, y: Double) {
                page = page.adding(text, x, y, line = line, order = line * 100)
                line += 1
            }
            for ((column, department) in listOf("CN", "ES").withIndex()) for (row in 0..1) {
                val x = 94.0 + column * 240
                val y = 182.0 + row * 45
                write("架空基礎$department", x, y)
                write("架空教員乙", x, y + 9)
                if (cellRoom) write("架空教室丙", x, y + 18)
            }
            if (remarks) write("４月２日（木）の架空基礎の試験会場は、CNが１年１組、ESが１年２組です。", 60.0, 400.0)
            return page
        }
        val noted = parse(page(remarks = true))
        val plain = parse(page(remarks = false))
        assertEquals(listOf("2026-04-01 CN ", "2026-04-01 ES ", "2026-04-02 CN 1年1組", "2026-04-02 ES 1年2組"),
            noted.lessons.map { "${it.date} ${it.subject.takeLast(2)} ${it.room}" }.sorted())
        assertEquals(plain.lessons, noted.lessons.map { it.copy(noteRoom = null) })
        val json = jp.n624.takupoke.core.common.storageJson
        assertEquals(noted, json.decodeFromString<SpecialScheduleAnalysis>(json.encodeToString(noted)))
        assertTrue(parse(page(remarks = true, cellRoom = true)).lessons.all { it.room == "架空教室丙" && it.noteRoom == null })
    }

    private fun failure(pages: List<PDFPageLayout>, kind: SpecialScheduleKind = exam, label: String? = null) =
        assertFailsWith<PDFParseError>(label) { parse(pages, kind) }

    private fun failure(page: PDFPageLayout, kind: SpecialScheduleKind = exam, label: String? = null) =
        failure(listOf(page), kind, label)

    private fun geometry(page: PDFPageLayout, lesson: SpecialScheduleLesson): PDFReturnGeometryRecorder {
        val recorder = PDFReturnGeometryRecorder(lesson)
        PDF239SpecialScheduleParser.parse(listOf(page), examReturn, "fictional", "fictional.pdf", recorder)
        return recorder
    }

    private fun SpecialScheduleAnalysis.lesson(className: String, date: String, period: Int) =
        lessons.first { it.className == className && it.date == date && it.period == period }

    /** Replaces the first line of the clock chart, or its consecutive entry on the right. */
    private fun replacingFirstTime(
        pages: List<PDFPageLayout>,
        text: String,
        consecutive: Boolean = false,
    ) = pages.map { page ->
        page.withoutGlyphs { it.y == 470.0 && if (consecutive) it.x >= 300 else it.x < 280 }
            .adding(text, if (consecutive) 300.0 else 20.0, 470.0, step = 4.0, height = 8.0, line = 9000, order = 90000)
    }

    @Test
    fun examReviewKeepsBlankScopeAndRejectsMissingProof() {
        val analysis = parse(examPages())
        assertTrue(analysis.validStrictComparisonCoverage)
        val previous = assertNotNull(analysis.strictComparisonSnapshot())
        assertEquals(17 * 5 * 6, previous.scope.slots.size)
        val blank = RecoveryManualComparison.Slot("1_1", "2026-04-01", 2)
        val occupied = RecoveryManualComparison.Slot("1_1", "2026-04-01", 1)
        assertEquals(emptyList(), previous.entries[blank])
        val next = previous.copy(entries = previous.entries + (blank to previous.entries.getValue(occupied)))
        val comparison = RecoveryManualComparison.compare(next, previous)
        assertTrue(comparison.available)
        assertEquals(listOf(blank), comparison.changes.map { it.slot })

        val legacy = assertNotNull(analysis.copy(strictComparisonCoverage = null).strictComparisonSnapshot())
        assertNull(legacy.entries[blank])
        assertFalse(RecoveryManualComparison.compare(next, legacy).available)
    }

    @Test
    fun examMayParseWithoutProvingAnUnsampledStripIsEmpty() {
        val pages = examPages()
        val strip = pages[0].copy(lines = pages[0].lines + PDFRule(105.0, 110.0, 105.0, 310.0))
            .adding("未", 101.0, 156.0)
        val complete = parse(pages)
        val partial = parse(listOf(strip) + pages.drop(1))
        assertTrue(complete.validStrictComparisonCoverage)
        assertEquals(complete.lessons, partial.lessons)
        assertNull(partial.strictComparisonCoverage)
    }

    @Test
    fun eachDateLabelDescribesOneWholeDay() {
        val valid = mapOf(
            "4月1日" to "2026-04-01", "４ 月 １ 日 （ 水 ）" to "2026-04-01",
            "4月1日水曜日" to "2026-04-01", "1月5日(火)" to "2027-01-05",
        )
        for ((label, expected) in valid) {
            val result = parse(flexibleExamPage(listOf("3-IT"), listOf(1), dateLabels = listOf(label)))
            assertEquals(listOf(expected), result.coveredDates, label)
            assertEquals(listOf(expected), result.lessons.map { it.date }, label)
        }
        val ambiguous = listOf(
            "4月1日〜4月3日", "4月1日・4月3日", "4月1日(取消・4月3日へ変更)", "4月1日(任意)",
            "4月1日(火)", "4月1日火曜日", "1月5日（水曜）",
        )
        for (label in ambiguous) {
            val page = flexibleExamPage(listOf("3-IT"), listOf(1), dateLabels = listOf(label))
            assertEquals(Stage.calendarDates, failure(page, label = label).stage, label)
            val mixed = flexibleExamPage(listOf("3-IT"), listOf(1, 2), dateLabels = listOf(label, "4月2日"))
            failure(mixed.withoutGlyphs { it.x >= 90 && 170 < it.y && it.y < 215 }, label = label)
        }
        val page = flexibleExamPage(listOf("3-IT"), listOf(1))
        fun withRemark(text: String) = page.adding(text, 55.0, 182.0, line = 9000, order = 10000)
        assertEquals(listOf("2026-04-01"), parse(withRemark("（水）")).coveredDates)
        assertEquals(Branch.b438, failure(withRemark("取消")).branch)
        assertEquals(Stage.calendarDates, failure(withRemark("（火）")).stage)
    }

    @Test
    fun segmentedCellTopBordersDefineTheCompleteExamBody() {
        val page = flexibleExamPage(listOf("2-CN"), listOf(1, 2))
        val segmented = page.copy(
            lines = page.lines.flatMap { rule ->
                if (!rule.horizontal) return@flatMap listOf(rule)
                listOf(PDFRule(0.0, rule.y1, 90.0, rule.y2)) +
                    (0 until 6).map { PDFRule(90.0 + it * 40, rule.y1, 130.0 + it * 40, rule.y2) }
            },
        )
        val result = parse(segmented)
        assertEquals(listOf("2026-04-01", "2026-04-02"), result.coveredDates)
        assertEquals(2, result.lessons.size)
        failure(segmented.withoutGlyphs { 170 < it.cy && it.cy < 215 })
    }

    private fun recover(page: PDFPageLayout, kind: SpecialScheduleKind): SpecialScheduleAnalysis {
        val (document, result) = RecoveryEngine.recover(listOf(page), kind.recoveryKind, RecoveryFixtures.digest)
        val period = SchoolDataPeriod(LocalDate.of(2026, 4, 6))
        return RecoveryConversion.special(RecoveryFixtures.preview(document, result, period))
    }

    private fun assertSameSchedule(expected: SpecialScheduleAnalysis, actual: SpecialScheduleAnalysis) {
        // Reading time and recovery evidence include details specific to the new input.
        assertEquals(expected.copy(parsedAt = actual.parsedAt, recovery = actual.recovery), actual)
        assertEquals(expected.recovery?.document?.requiredSlots, actual.recovery?.document?.requiredSlots)
    }

    @Test
    fun examSpacerPreservesEverySlotInBothReaders() {
        val base = RecoveryFixtures.pages("exam-plain").single()
        val spaced = base.copy(
            glyphs = base.glyphs.map { if (it.y in 170.0..260.0) it.copy(y = it.y + 10) else it },
            lines = base.lines.map { it.copy(y1 = it.y1 + 10, y2 = it.y2 + 10) } + PDFRule(0.0, 170.0, 330.0, 170.0),
        )
        for (read in listOf<(PDFPageLayout) -> SpecialScheduleAnalysis>({ parse(it) }, { recover(it, exam) })) {
            val expected = read(base)
            assertEquals((1..6).toSet(), expected.periodTimes.keys)
            assertEquals(listOf("3_IT"), expected.coveredClasses)
            assertEquals(listOf("2026-04-01", "2026-04-02"), expected.coveredDates)
            assertEquals(expected.coveredDates.map { it to 1 }, expected.lessons.map { it.date to it.period })
            assertSameSchedule(expected, read(spaced))
            for (input in listOf(
                spaced.adding("未", 15.0, 172.0),
                spaced.adding("未", 310.0, 172.0),
                spaced.withoutGlyphs { it.cy in 180.0..225.0 },
                spaced.withoutGlyphs { it.cy in 225.0..270.0 },
                base.withoutGlyphs { it.cy in 170.0..215.0 },
                base.withoutGlyphs { it.cy in 215.0..260.0 },
            )) assertFailsWith<PDFParseError> { read(input) }
        }
    }

    @Test
    fun returnDatesBelongToOneHeadingRowAcrossFiveGroups() {
        fun checkPage(base: PDFPageLayout, lessons: Int, read: (PDFPageLayout) -> SpecialScheduleAnalysis) {
            val expected = read(base)
            assertEquals((1..8).toSet(), expected.periodTimes.keys)
            assertEquals((1..5).map { "2026-04-0$it" }, expected.coveredDates)
            assertEquals(17, expected.coveredClasses.size)
            assertEquals(lessons, expected.lessons.size)
            for (gap in listOf(45, 50, 55, 130)) {
                val shift = if (gap == 130) 100 else 0
                val spaced = base.copy(
                    glyphs = base.glyphs.map {
                        when {
                            it.y == 70.0 -> it.copy(y = 100.0 + shift - gap)
                            it.y in 100.0..545.0 -> it.copy(y = it.y + shift)
                            else -> it
                        }
                    },
                    lines = base.lines.map { it.copy(y1 = it.y1 + shift, y2 = it.y2 + shift) },
                )
                assertSameSchedule(expected, read(spaced))
                assertSameSchedule(expected, read(spaced.adding("補足", 250.0, 85.0 + shift)))
                if (gap == 130) {
                    val higher = spaced.adding("4/6", 790.0, 40.0)
                    assertSameSchedule(expected, read(higher))
                    val secondLine = higher.adding("4/1", 150.0, 40.0).adding("4/2", 470.0, 40.0)
                        .adding("4/4", 1110.0, 40.0).adding("4/5", 1430.0, 40.0)
                    assertSameSchedule(expected, read(secondLine))
                    assertFailsWith<PDFParseError> { read(spaced.adding("4/6", 790.0, 85.0)) }
                }
            }
            val crossingRule = base.copy(lines = base.lines + PDFRule(795.0, 65.0, 795.0, 80.0))
            val uneven = base.copy(glyphs = base.glyphs.map {
                if (it.y == 70.0 && it.x in 790.0..810.0) it.copy(y = 71.5) else it
            })
            for (input in listOf(
                base.adding("学年", 30.0, 70.0),
                base.adding("クラス", 110.0, 70.0),
                base.adding("水", 180.0, 70.0),
                base.adding("備考", 1750.0, 70.0),
                base.adding("備考", 740.0, 70.0),
                base.adding("補足", 250.0, 85.0),
                uneven, crossingRule,
            )) assertSameSchedule(expected, read(input))

            val missing = base.withoutGlyphs { it.y == 70.0 && it.x in 790.0..810.0 }
            // A date 60 points above the periods falls inside only recovery's original band.
            val higherDate = base.adding("4/6", 790.0, 40.0)
            val withNote = missing.adding("備考", 740.0, 70.0).adding("4/6", 790.0, 70.0)
            if (expected.recovery == null) {
                assertSameSchedule(expected, read(higherDate))
                assertEquals(Branch.b400, assertFailsWith<PDFParseError> { read(withNote) }.branch)
            } else {
                assertFailsWith<PDFParseError> { read(higherDate) }
                // Recovery checks the printed end of the normal-time range against the latest date.
                assertFailsWith<PDFParseError> { read(withNote) }
            }
            for (input in listOf(
                missing,
                base.adding("4/6", 790.0, 60.0),
                base.adding("4/6", 850.0, 70.0),
                base.adding("4/6", 790.0, 85.0),
                missing.adding("4/6", 790.0, 85.0),
                missing.adding("4/6", 500.0, 70.0),
                missing.adding("4/3", 765.0, 70.0),
                missing.adding("4/3", 790.0, 40.0),
            )) assertFailsWith<PDFParseError> { read(input) }
        }
        checkPage(returnPageWithSplitCell(), 7) { parse(it, examReturn) }
        checkPage(RecoveryFixtures.pages("return-merged").single(), 5) { recover(it, examReturn) }
    }

    @Test
    fun returnDatesFitAgainstEitherRuledEdgeButCannotStraddleIt() {
        fun checkPage(base: PDFPageLayout, count: Int, read: (PDFPageLayout) -> SpecialScheduleAnalysis) {
            val expected = read(base)
            assertEquals((1..8).toSet(), expected.periodTimes.keys)
            assertEquals(count, expected.lessons.size)
            for (day in 0..4) {
                val left = 140.0 + day * 320
                val right = left + 320
                fun moved(x: Double) = base.copy(glyphs = base.glyphs.map {
                    if (it.y == 70.0 && it.x in left..right) it.copy(x = x + (it.x - left - 10)) else it
                })
                for (x in listOf(left, right - 16, right - 12)) assertSameSchedule(expected, read(moved(x)))
                for (x in listOf(left - 4, right - 8)) assertFailsWith<PDFParseError> { read(moved(x)) }
            }
        }
        checkPage(returnPageWithSplitCell(), 7) { parse(it, examReturn) }
        checkPage(RecoveryFixtures.pages("return-merged").single(), 5) { recover(it, examReturn) }
    }

    @Test
    fun onlyMissingDayBordersUsePeriodCentres() {
        val base = returnPageWithSplitCell().withoutLines { it.vertical && it.x1 == 780.0 }
        val periods = PDF239SpecialScheduleParser.periodHeader(base, "12345678", 5)
        val expected = listOf(140.0, 460.0, 772.0, 1100.0, 1420.0, 1740.0)
        assertEquals(expected, returnDayEdges(PDF239Grid(base), periods, 72.0))
        val ruled = base.copy(lines = base.lines + PDFRule(784.0, 60.0, 784.0, 80.0))
        assertEquals(expected.map { if (it == 772.0) 784.0 else it }, returnDayEdges(PDF239Grid(ruled), periods, 72.0))
    }

    @Test
    fun everyOrdinaryDateUsesThePrintedIntervalRegardlessOfColumnOrder() {
        val base = returnPageWithSplitCell()
        val expected = parse(base, examReturn)
        assertEquals(7, expected.lessons.size)
        assertEquals((1..8).toSet(), expected.periodTimes.keys)
        val reordered = returnPageWithSplitCell(listOf(1, 4, 5, 2, 3))
        val input = reordered.copy(glyphs = reordered.glyphs.filterNot { it.y == 670.0 } + base.glyphs.filter { it.y == 670.0 })
        val lessons = expected.lessons.map { if (it.date == "2026-04-02") it.copy(date = "2026-04-04") else it }
        assertSameSchedule(expected.copy(lessons = lessons), parse(input, examReturn))
        for (days in listOf(listOf(1, 3, 2, 5, 6), listOf(1, 2, 3, 6, 5))) {
            assertEquals(Branch.b400, failure(returnPageWithSplitCell(days), examReturn).branch)
        }
    }

    /** 2月 stands at the end of 12月 too, but that note speaks of other days. */
    @Test
    fun aNoteAboutDecemberDoesNotGiveTheTimesOfFebruary() {
        val base = returnPageWithSplitCell().withoutGlyphs { it.y == 70.0 && it.x >= 140 || it.y == 650.0 || it.y == 670.0 }
        val dated = (0 until 5).fold(base) { page, day -> page.adding("2/${day + 1}", 150.0 + day * 320, 70.0, step = 4.0) }
        for ((scope, usual, before) in listOf(
            Triple("2", "2", ""), Triple("2", "12", ""), Triple("12", "2", ""), Triple("2", "2", "1"),
            Triple("02", "02", ""),
        )) {
            // A number further left in the same row belongs to another text.
            val page = dated.adding("${scope}月1日の時間割は以下のとおりです。", 1300.0, 650.0, step = 4.0)
                .adding("${usual}月2日~5日は通常の授業日どおりの授業時間です。", 1300.0, 670.0, step = 4.0)
                .adding(before, 1200.0, 670.0, step = 4.0)
            if (scope.toInt() == 2 && usual.toInt() == 2) {
                assertEquals(5, parse(page, examReturn).coveredDates.size, before)
            } else {
                assertEquals(Branch.b400, failure(page, examReturn).branch, "$scope $usual")
            }
            if (scope == "12") {
                assertFailsWith<PDFParseError> {
                    RecoveryDocumentBuilder.build(listOf(page), RecoveryDocumentKind.`return`, RecoveryFixtures.digest)
                }
            }
        }
    }

    /** ① is compared as the digit 1, but it only numbers the note. */
    @Test
    fun aNumberedReturnNoteStillGivesItsOwnDate() {
        val base = returnPageWithSplitCell()
        val expected = parse(base, examReturn)
        for (sign in listOf("①", "⑴", "⒈", "²")) {
            val page = base.adding(sign, 1296.0, 650.0, step = 4.0).adding(sign, 1296.0, 670.0, step = 4.0)
            assertSameSchedule(expected, parse(page, examReturn))
        }
        for (digit in listOf("1", "１")) {
            assertEquals(Branch.b400, failure(base.adding(digit, 1296.0, 650.0, step = 4.0), examReturn).branch)
        }
    }

    @Test
    fun aReturnNoteCanContinueInTheNextRow() {
        val base = returnPageWithSplitCell()
        val note = "4月2日~5日は通常の授業日どおりの授業時間です。"
        val expected = parse(base, examReturn)
        for (cut in listOf(1, 3, 5, 12)) {
            val page = base.withoutGlyphs { it.y == 670.0 }
                .adding(note.take(cut), 1300.0, 670.0, step = 4.0).adding(note.drop(cut), 1300.0, 680.0, step = 4.0)
            assertSameSchedule(expected, parse(page, examReturn))
        }
    }

    @Test
    fun shuffledCellsShareOneHeightIndexPerPage() {
        val base = returnPageWithSplitCell()
        val drawing = SpecialDrawing(ordered = false)
        for (row in 0 until 17) for (column in 0 until 40) {
            for ((line, text) in listOf("科目$column", "担当$row", "教室甲").withIndex()) {
                drawing.write(text, 145.0 + column * 40, 123.0 + row * 25 + line * 7, 3.0, 4.0)
            }
        }
        val full = base.copy(
            glyphs = base.glyphs.filterNot { it.x >= 140 && it.y in 120.0..545.0 } +
                drawing.page(base.width, base.height).glyphs,
            lines = base.lines.filterNot { it.horizontal && it.y1 == 332.5 }.map {
                if (it.vertical && it.y1 == 145.0) it.copy(y1 = 110.0) else it
            },
        )
        for ((page, kind, count) in listOf(Triple(full, examReturn, 680), Triple(examPage(1), exam, 15))) {
            val expected = parse(page, kind)
            assertEquals(count, expected.lessons.size)
            assertEquals((1..kind.periodCount).toSet(), expected.periodTimes.keys)
            val shuffled = page.glyphs.shuffled(Random(17))
            val counted = object : AbstractList<PDFGlyph>() {
                override val size = shuffled.size
                var reads = 0
                override fun get(index: Int): PDFGlyph {
                    // Eight passes for page validation, headings and structure, one for the height index.
                    check(++reads <= size * 9)
                    return shuffled[index]
                }
            }
            assertSameSchedule(expected, parse(page.copy(glyphs = counted), kind))
        }
        var checks = 0
        val error = assertFailsWith<PDFParseError> {
            SpecialScheduleParser.parse(listOf(full), examReturn, "fictional", "fictional.pdf") {
                if (++checks == 30) throw PDFParseError(Code.cancelled)
            }
        }
        assertEquals(Code.cancelled, error.code)
    }

    @Test
    fun aFullWidthDividerCannotHideLessonsBesideAnExamDate() {
        val base = flexibleExamPage(listOf("2-CN"), listOf(1, 2, 3))
        val expected = parse(base)
        assertEquals((1..6).toSet(), expected.periodTimes.keys)
        assertEquals((1..3).map { "2026-04-0$it" to 1 }, expected.lessons.map { it.date to it.period })
        for (row in 0..2) {
            val top = 170.0 + row * 45
            for (divider in listOf(top + 10, top + 35)) {
                val y = if (divider == top + 10) top + 2 else top + 37
                val page = base.copy(lines = base.lines + PDFRule(0.0, divider, 330.0, divider))
                    .adding("架空追加", 292.0, y)
                val error = failure(page)
                assertEquals(Code.ambiguous to Stage.calendarDates, error.code to error.stage)
            }
        }
    }

    @Test
    fun blankRuledExamEdgeRowsCannotDisappearFromScope() {
        for (row in listOf(0, 2)) {
            val page = flexibleExamPage(listOf("2-CN"), listOf(1, 2, 3))
            failure(page.withoutGlyphs { 170 + row * 45 < it.cy && it.cy < 215 + row * 45 })
        }
    }

    @Test
    fun declaredExamPageCountMustMatchTheSelectedDocument() {
        parse(flexibleExamPage(listOf("2-CN"), listOf(1, 2), declaredPages = 1))
        assertEquals(Branch.b434, failure(flexibleExamPage(listOf("2-CN"), listOf(1, 2), declaredPages = 2)).branch)
    }

    @Test
    fun examUsesHeadersForPageOrderColumnsDaysAndScope() {
        val result = parse(
            listOf(
                flexibleExamPage(listOf("1年", "2年"), listOf(4, 5)),
                flexibleExamPage(listOf("1-1", "1-2"), listOf(1, 2, 3)),
                flexibleExamPage(listOf("2-CN"), listOf(1, 2, 3)),
                flexibleExamPage(listOf("1-1"), listOf(4, 5)),
            ),
        )
        assertEquals(listOf("1_1", "1_2", "2_CN", "AI_1", "AI_2"), result.coveredClasses)
        assertEquals(5, result.coveredDates.size)
        assertEquals(15, result.lessons.size)
        assertTrue(result.applies("2026-04-04", "1_1"))
        assertFalse(result.applies("2026-04-04", "1_2"))
        assertFalse(result.applies("2026-04-01", "AI_1"))
        assertTrue(result.validScopes)
        val restored = Json.decodeFromString<SpecialScheduleAnalysis>(Json.encodeToString(result))
        assertEquals(result, restored)
        assertFalse(restored.applies("2026-04-04", "1_2"))
        assertFalse(result.copy(coveredClasses = result.coveredClasses + "3_IT").validScopes)
    }

    @Test
    fun examRejectsDuplicateScopeAndMissingHeadersWithoutDiscardingBody() {
        val original = flexibleExamPage(listOf("2-CN"), listOf(1, 2, 3))
        failure(flexibleExamPage(listOf("2-CN", "3-IT"), listOf(1)).withoutLines { it.vertical && it.x1 == 330.0 })
        failure(original.withoutLines { it.horizontal && it.y1 == 215.0 })
        assertEquals(Branch.b427, failure(listOf(original, original)).branch)
        failure(original.withoutGlyphs { it.x < 240 && it.y == 110.0 })
        failure(original.withoutGlyphs { it.x < 90 && it.y == 227.0 })
    }

    @Test
    fun fivePageExamAndReorderedSixPageExamKeepEveryLesson() {
        val five = parse((1..5).map { examPage(it) })
        assertEquals(15, five.coveredClasses.size)
        assertEquals(75, five.lessons.size)
        val six = parse(listOf(6, 3, 1, 5, 2, 4).map { examPage(it) })
        assertEquals(17, six.coveredClasses.size)
        assertEquals(85, six.lessons.size)
        assertEquals(setOf(1), six.lessons.filter { it.className.startsWith("AI_") }.map { it.page }.toSet())
    }

    @Test
    fun periodHeadingsDoNotTruncateNumericTokens() {
        val original = examPages()
        val headings = listOf(
            "11時限目8:50~9:35", "1時限目7:00~8:500", "١1時限目8:50~9:35", "\uD801\uDCA11時限目8:50~9:35",
        )
        for (text in headings) {
            assertEquals(Stage.periodHeading, failure(replacingFirstTime(original, text), label = text).stage, text)
        }
        for (invalid in listOf("9:50~10:35:30", "9:50~10:35 : 30", "９：５０〜１０：３５．５")) {
            val times = SpecialScheduleFixtures.examTimes.toMutableList().also { it[1] = invalid }
            assertEquals(Stage.periodHeading, failure(examPages(times = times), label = invalid).stage, invalid)
        }
    }

    @Test
    fun consecutiveHeadingsDoNotAdoptNumericSuffix() {
        val original = examPages(mergedFirstTwo = true)
        val headings = listOf(
            "11・2時限連続7:00~8:00", "1・2時限連続7:00~8:500", "1・2時限連続8:50~10:20:30",
            "9・1・2時限連続8:50~10:20", "9 ･ 1･2時限連続8:50~10:20",
        )
        for (text in headings) {
            val pages = replacingFirstTime(original, text, consecutive = true)
            assertEquals(Branch.b424, failure(pages, label = text).branch, text)
        }
    }

    @Test
    fun returnMergedLessonRejectsAPartialPeriodList() {
        fun page(heading: String) = returnPageWithSplitCell().adding(heading, 20.0, 910.0, step = 4.0)
        for (text in listOf("4・5・6時限連続9:30~11:50", "4･5・6時限連続9:30~11:50", "3・4・5・6時限連続9:30~11:50")) {
            assertEquals(Branch.b424, failure(page(text), examReturn, text).branch, text)
        }
        val merged = parse(page("5・6時限連続10:30~11:50"), examReturn).lessons
            .filter { it.date == "2026-04-01" && it.className == "1_1" && it.spanStart == 5 && it.spanEnd == 6 }
        assertEquals(listOf(5, 6), merged.map { it.period })
        assertTrue(merged.all { it.timeRange == "10:30〜11:50" })
    }

    @Test
    fun missingContinuousHeadingKeepsVerifiedSinglePeriodFallback() {
        val result = parse(replacingFirstTime(examPages(mergedFirstTwo = true), "", consecutive = true))
        assertEquals(86, result.lessons.size)
        assertEquals("08:50〜10:35", result.lessons.first { it.className == "1_1" && it.spanEnd == 2 }.timeRange)
    }

    @Test
    fun wholeNumericTokensRetainAdjacentAndWidthNormalizedHeadings() {
        for (text in listOf("1時限目8:50~9:35", "１ 時限目 ８：５０〜９：３５")) {
            // The same geometric row also contains the independent continuous
            // chart at x=300. Normalization must not join their numeric tokens.
            val result = parse(replacingFirstTime(examPages(mergedFirstTwo = true), text))
            assertEquals(86, result.lessons.size)
            assertEquals("08:50〜09:35", result.periodTimes[1])
            assertEquals("08:50〜10:20", result.lessons.first { it.className == "1_1" && it.spanEnd == 2 }.timeRange)
        }
        val separate = replacingFirstTime(examPages(), "1時限目8:50~9:35・2時限目9:35~10:35")
            .map { page -> page.withoutGlyphs { it.y == 485.0 && it.x < 280 } }
        assertEquals("09:35〜10:35", parse(separate).periodTimes[2])
    }

    @Test
    fun mergedCellRetainsRawClockButItsRemainingFragmentUsesPeriodClock() {
        val result = parse(examPages(mergedFirstTwo = true))
        val lesson = result.lesson("1_1", "2026-04-01", 2)
        assertEquals(1 to 2, lesson.spanStart to lesson.spanEnd)
        assertEquals("08:50〜10:20", lesson.timeRange)
        assertEquals("08:50〜10:20", result.displayTime(lesson, 1..2))
        assertEquals("09:50〜10:35", result.displayTime(lesson, 2..2))
        assertNull(result.displayTime(lesson, 3..4))
    }

    @Test
    fun aDividerClippedBelowTheFirstDateKeepsTheMergedExamClock() {
        val pages = replacingFirstTime(examPages(), "", consecutive = true)
        val first = pages.first().withoutLines { it.vertical && it.x1 == 140.0 }
        val reader = PDF239PathReader(PDF239DisplayTransform(0.0, 0.0, first.width, first.height, 0))
        reader.operation("m", listOf(140.0, first.height - 110))
        reader.operation("l", listOf(140.0, first.height - 310))
        reader.operation("S", clip = PDFBox(0.0, 150.0, first.width, first.height), strokeRadius = 0.5)
        val result = parse(listOf(first.copy(lines = first.lines + reader.lines)) + pages.drop(1))
        assertEquals("08:50〜10:35", result.lesson("1_1", "2026-04-01", 1).timeRange)
        assertEquals(1, result.lesson("1_1", "2026-04-01", 2).spanStart)
        assertEquals(1, result.lesson("1_1", "2026-04-02", 1).spanEnd)
    }

    @Test
    fun aDottedDividerSeparatesTwoExamsLikeASolidOne() {
        val page = flexibleExamPage(listOf("1-1", "1-2", "1-3"), listOf(1, 2, 3, 4, 5))
        val y = 188.5
        val reader = PDF239PathReader(PDF239DisplayTransform(0.0, 0.0, page.width, page.height, 0), dottedRules = true)
        for (rule in page.lines) {
            reader.operation("m", listOf(rule.x1, page.height - rule.y1))
            reader.operation("l", listOf(rule.x2, page.height - rule.y2))
        }
        reader.operation("S")
        // A dotted underline below the subject on the second day divides nothing.
        for (i in 0 until 15) reader.operation("re", listOf(94.0 + i, page.height - 233.5, 0.5, 0.5))
        for (i in 0 until 720) reader.operation("re", listOf(90.0 + i, page.height - y - 0.25, 0.5, 0.5))
        reader.operation("f")
        val dotted = parse(page.copy(lines = reader.finish()))
        val cell = dotted.lessons.filter { it.className == "1_1" && it.date == "2026-04-01" && it.period == 1 }
        assertEquals(listOf(listOf("架空科目甲"), listOf("架空教員乙", "架空教室丙")), cell.map { it.lines })
        assertEquals(parse(page.copy(lines = page.lines + PDFRule(90.0, y, 810.0, y))).lessons, dotted.lessons)
        assertEquals(1, parse(page).lessons.count { it.className == "1_1" && it.date == "2026-04-01" && it.period == 1 })
    }

    @Test
    fun aSmallGapBetweenClippedDividersKeepsExamPeriodsSeparate() {
        val page = examPage(1).withoutLines { it.vertical && it.x1 == 140.0 }
        fun clipped(end: Double, start: Double): PDFPageLayout {
            val reader = PDF239PathReader(PDF239DisplayTransform(0.0, 0.0, page.width, page.height, 0))
            for (clip in listOf(PDFBox(0.0, start, page.width, page.height), PDFBox(0.0, 0.0, page.width, end))) {
                reader.operation("m", listOf(140.0, page.height - 110))
                reader.operation("l", listOf(140.0, page.height - 310))
                reader.operation("S", clip = clip, strokeRadius = 0.5)
            }
            return page.copy(lines = page.lines + reader.lines)
        }
        val split = clipped(129.0, 131.0)
        val result = parse(split)
        val first = result.lesson("1_1", "2026-04-01", 1)
        assertEquals(1 to 1, first.spanStart to first.spanEnd)
        assertEquals("08:50〜09:35", first.timeRange)
        assertTrue(result.lessons.none { it.className == "1_1" && it.date == first.date && it.period == 2 })
        assertTrue(result.validStrictComparisonCoverage)
        fun recoveryCell(input: PDFPageLayout) = RecoverySheet(input, 1, RecoveryDocumentKind.exam) {}.grid.lessonBox(120.0, 130.0)
        assertEquals(PDFBox(100.0, 110.0, 140.0, 150.0), recoveryCell(split))
        for (gap in listOf(clipped(120.0, 140.0), clipped(115.0, 125.0))) {
            val error = failure(gap)
            assertEquals(Code.ambiguous to Stage.gridCell, error.code to error.stage)
            assertEquals(Code.ambiguous, assertFailsWith<PDFParseError> { recoveryCell(gap) }.code)
        }
    }

    @Test
    fun anOpenNotesBoxDoesNotExtendTheExamDateColumn() {
        val page = examPage(1)
        val border = page.lines.single { it.vertical && it.x1 == 100.0 }
        val expected = parse(page)
        val left = page.lines.filter { it.vertical }.minOf { it.x1 }
        val frame = PDFRule(left, 310.0, left, 350.0)
        for (end in listOf(309.75, 310.0, 310.25)) for (outer in listOf(emptyList(), listOf(frame))) {
            val input = page.copy(lines = page.lines - border + outer + listOf(
                border.copy(y2 = end), PDFRule(100.0, 312.5, 100.0, 350.0),
                PDFRule(200.0, 312.5, 200.0, 350.0), PDFRule(100.0, 350.0, 200.0, 350.0),
            ))
            val result = parse(input)
            assertEquals(expected.coveredDates, result.coveredDates)
            assertEquals(expected.lessons, result.lessons)
            assertEquals(input, RecoverySheet(input, 1, RecoveryDocumentKind.exam) {}.page)
        }
    }

    @Test
    fun severalSmallGapsInOneExamDividerKeepThePeriodsSeparate() {
        val page = examPage(1)
        val rule = page.lines.single { it.vertical && it.x1 == 140.0 }
        fun recovered(layout: PDFPageLayout) =
            RecoverySheet(layout, 1, RecoveryDocumentKind.exam) {}.grid.lessonBox(120.0, 130.0)
        for (middle in listOf(
            listOf(131.25 to 140.0), listOf(131.25 to 135.0, 135.0 to 140.0), listOf(131.25 to 136.0, 134.0 to 140.0),
        )) {
            val input = page.copy(
                lines = page.lines - rule + rule.copy(y1 = 142.5) +
                    middle.map { (top, bottom) -> rule.copy(y1 = top, y2 = bottom) } + rule.copy(y2 = 128.75),
            )
            assertEquals(parse(page).lessons, parse(input).lessons)
            assertEquals(recovered(page), recovered(input))
        }
    }

    @Test
    fun examDiagnosticsDistinguishMissingAndMisplacedHeadingsFromMissingRows() {
        val page = flexibleExamPage(listOf("2-CN"), listOf(1, 2))
        fun rejected(input: PDFPageLayout, expected: Branch, code: Code, stage: Stage?, number: Int? = 1) {
            assertEquals(PDFParseError(code, page = number, stage = stage, branch = expected), failure(input), expected.rawValue)
        }
        rejected(page.copy(width = 5000.01), Branch.b395, Code.limit, null)
        rejected(page.copy(height = Double.NaN), Branch.b395, Code.limit, null)
        rejected(page.withoutGlyphs { it.y == 150.0 }, Branch.b387, Code.unsupported, Stage.periodHeading, null)
        rejected(page.withoutGlyphs { it.y == 110.0 }, Branch.b404, Code.unsupported, Stage.classLabel)
        rejected(page.withoutLines { it.vertical }, Branch.b429, Code.unsupported, Stage.gridRow)
        rejected(flexibleExamPage(listOf("2-CN"), listOf(1, 1)), Branch.b403, Code.unsupported, Stage.calendarDates)
        rejected(page.withoutGlyphs { it.y > 215 && it.y < 260 && it.x < 90 }, Branch.b430, Code.ambiguous, Stage.calendarDates)
        rejected(page.withoutGlyphs { it.y > 215 && it.y < 260 }, Branch.b435, Code.ambiguous, Stage.calendarDates)
        rejected(page.withoutGlyphs { it.y in 170.0..260.0 && it.x > 90 }, Branch.b388, Code.unsupported, null, null)
        val misplaced = page.copy(glyphs = page.glyphs.map { if (it.y == 110.0) it.copy(x = it.x + 300) else it })
        rejected(misplaced, Branch.b431, Code.ambiguous, Stage.classLabel)
        val adjacent = flexibleExamPage(listOf("2-CN", "2-ES"), listOf(1, 2))
        rejected(adjacent.withoutLines { it.vertical && it.x1 == 330.0 }, Branch.b432, Code.ambiguous, Stage.gridCell)
        for (text in listOf("7時限目14:00~14:40", "1時限目8:00~8:40", "1時限目8:40~8:00")) {
            rejected(page.adding(text, 20.0, 620.0), Branch.b407, Code.ambiguous, Stage.periodHeading)
        }
        for (text in listOf("2・1時限連続8:00~9:40", "1・7時限連続8:00~14:40")) {
            rejected(page.adding(text, 20.0, 620.0), Branch.b406, Code.ambiguous, Stage.periodHeading)
        }
        val base = parse(page)
        assertEquals(base.lessons, parse(page.copy(width = 5000.0)).lessons)
        assertEquals(listOf("2026-04-01", "2026-04-02"), base.coveredDates)
        assertEquals(listOf("2_CN"), base.coveredClasses)
        assertEquals(2, base.lessons.size)
        assertEquals(6, base.periodTimes.size)
    }

    @Test
    fun examPagesMustAgreeOnTheYearAndAllSixClocks() {
        val first = flexibleExamPage(listOf("2-CN"), listOf(1, 2))
        val second = flexibleExamPage(listOf("2-ES"), listOf(1, 2))
        val changedYear = second.copy(glyphs = second.glyphs.map {
            if (it.y == 20.0 && it.text == "8") it.copy(text = "9") else it
        })
        val changedTime = second.withoutGlyphs { it.y == 496.0 }.adding("1時限目8:01~8:40", 20.0, 496.0)
        assertEquals(PDFParseError(Code.ambiguous, 2, Stage.yearHeading, branch = Branch.b393), failure(listOf(first, changedYear)))
        assertEquals(PDFParseError(Code.ambiguous, 2, Stage.periodHeading, branch = Branch.b392), failure(listOf(first, changedTime)))
        val result = parse(listOf(first, second))
        val expected = parse(first).lessons.flatMap { listOf(it, it.copy(className = "2_ES", page = 2)) }
        assertEquals(expected, result.lessons)
        assertEquals((1..6).associateWith { "%02d:00〜%02d:40".format(java.util.Locale.ROOT, it + 7, it + 7) }, result.periodTimes)
    }

    @Test
    fun returnDiagnosticsSeparateDateLabelsFromClockNotesAndDuplicateClasses() {
        val base = returnPageWithSplitCell()
        fun rejected(page: PDFPageLayout, branch: Branch, stage: Stage, code: Code = Code.unsupported) {
            assertEquals(PDFParseError(code, 1, stage, branch = branch), failure(page, examReturn))
        }
        rejected(base.withoutGlyphs { it.y == 650.0 }, Branch.b400, Stage.periodHeading)
        rejected(returnPageWithSplitCell(listOf(1, 2, 3, 4, 4)), Branch.b401, Stage.calendarDates)
        val narrow = base.copy(glyphs = base.glyphs.map { if (it.y == 100.0) it.copy(x = it.x / 10) else it })
        rejected(narrow, Branch.b402, Stage.periodHeading)
        val displaced = base.copy(glyphs = base.glyphs.map {
            if (it.x == 30.0 && it.y == 157.0) it.copy(y = 320.0) else it
        })
        rejected(displaced, Branch.b398, Stage.gradeLabel, Code.ambiguous)
        val duplicate = base.copy(glyphs = base.glyphs.map { if (it.x == 124.0 && it.y == 157.0) it.copy(text = "1") else it })
        rejected(duplicate, Branch.b397, Stage.duplicateClass, Code.ambiguous)
        val full = (0..7).fold(base) { page, i -> page.adding("字", 142.0, 121.0 + i * 2.75, height = 1.0) }
        val expected = parse(base, examReturn).lessons
        val accepted = parse(full, examReturn).lessons
        assertEquals(listOf(SpecialScheduleLesson("2026-04-01", "1_1", 1, 1, 1, "07:00〜07:40", List(8) { "字" }, 1)) + expected, accepted)
        rejected(full.adding("字", 142.0, 144.0, height = 0.5), Branch.b386, Stage.lessonLines, Code.ambiguous)
    }

    @Test
    fun examCellMustCoverTheRequestedPeriodEvenAtTheEdge() {
        val page = flexibleExamPage(listOf("2-CN"), listOf(1, 2))
        val date = LocalDate.of(2026, 4, 1)
        val times = PDF239SpecialScheduleParser.Times(parse(page).periodTimes, emptyMap())
        fun read(right: Double) = PDF239SpecialScheduleParser.lessons(
            PDF239Grid(page), PDFBox(90.0, 170.0, right, 215.0), date, "2_CN", 2,
            listOf(110.0, 150.0, 190.0, 230.0, 270.0, 310.0), times, 1,
        )
        val expected = SpecialScheduleLesson(
            date.toString(), "2_CN", 2, 1, 2, "08:00〜09:40", listOf("架空科目甲", "架空教員乙", "架空教室丙"), 1,
        )
        assertEquals(listOf(expected), read(150.51))
        assertEquals(PDFParseError(Code.ambiguous, 1, Stage.gridCell, branch = Branch.b385), assertFailsWith<PDFParseError> { read(150.5) })
    }

    @Test
    fun examRecordLimitCountsAllPeriodsOfAllPages() {
        val groups = ('A'..'T').map { "2-A$it" }
        val base = flexibleExamPage(groups, (1..7).toList())
        val page = base.withoutLines { it.vertical && it.x1 > 90 && (it.x1 - 90) % 240 != 0.0 }
        val one = parse(page)
        assertEquals(840, one.lessons.size)
        assertEquals((1..7).flatMap { day ->
            groups.flatMap { group ->
                (1..6).map { period ->
                    SpecialScheduleLesson(
                        "2026-04-0$day", group.replace('-', '_'), period, 1, 6, "08:00〜13:40",
                        listOf("架空科目甲", "架空教員乙", "架空教室丙"), 1,
                    )
                }
            }
        }, one.lessons)
        assertEquals(PDFParseError(Code.limit, branch = Branch.b389), failure(List(12) { page }))
    }

    @Test
    fun interruptedExamDividerDoesNotExtendTheFirstPeriod() {
        val base = flexibleExamPage(listOf("2-CN"), listOf(1, 2))
        val divider = base.lines.single { it.vertical && it.x1 == 130.0 }
        fun split(gap: Double) = base.copy(
            lines = base.lines - divider + divider.copy(y2 = 192.5 - gap / 2) + divider.copy(y1 = 192.5 + gap / 2),
        )
        val original = parse(base)
        val expected = (1..2).map { day ->
            SpecialScheduleLesson(
                "2026-04-0$day", "2_CN", 1, 1, 1, "08:00〜08:40",
                listOf("架空科目甲", "架空教員乙", "架空教室丙"), 1,
            )
        }
        assertEquals(expected, original.lessons)
        assertEquals((1..6).toList(), original.periodTimes.keys.sorted())
        for (gap in listOf(0.5, 2.0, 3.0)) {
            val result = parse(split(gap))
            assertEquals(expected, result.lessons, "gap=$gap")
            assertEquals(original.periodTimes, result.periodTimes)
            assertEquals(original.strictComparisonCoverage, result.strictComparisonCoverage)
        }
        val error = failure(split(12.0))
        assertEquals(Code.ambiguous, error.code)
        assertEquals(Stage.gridCell, error.stage)
        assertEquals(1, error.page)
    }

    @Test
    fun smallGapsAndOverlapsKeepReturnHeadingsOutOfLessons() {
        val expected = parse(returnPageWithMergedClassHeader(includeHeadings = false), examReturn)
        val base = returnPageWithMergedClassHeader()
        val rule = base.lines.single { it.horizontal && it.y1 == 120.0 }
        for (end in listOf(458.0, 460.0, 461.0)) {
            val pieces = (0..4).map {
                rule.copy(x1 = 140.0 + it * 320, x2 = if (it == 4) 1740.0 else end + it * 320)
            }
            val result = parse(base.copy(lines = base.lines - rule + pieces), examReturn)
            assertEquals(expected.lessons, result.lessons, "end=$end")
            assertEquals(expected.periodTimes, result.periodTimes)
            assertEquals(expected.coveredClasses, result.coveredClasses)
            assertFalse(result.lessons.flatMap { it.lines }.any { "ｺﾏ" in it || "コマ" in it })
        }
    }

    @Test
    fun specialRulesCloseGapsThroughThreePointsAtCrossingsAndInsideCells() {
        for (kind in listOf(exam, examReturn)) {
            val page = if (kind == exam) examPage(1) else returnPageWithSplitCell().adding("架空甲", 148.0, 128.0)
            val recovery = if (kind == exam) RecoveryDocumentKind.exam else RecoveryDocumentKind.`return`
            val expected = parse(page, kind)
            val x = if (kind == exam) 120.0 else 152.0
            val y = if (kind == exam) 130.0 else 132.5
            val cell = PDF239Grid(page).box(x, y)
            for (vertical in listOf(true, false)) {
                val rule = page.lines.single {
                    if (vertical) it.vertical && it.x1 == cell.right else it.horizontal && it.y1 == cell.top
                }
                for (crossing in listOf(false, true)) {
                    val center = when {
                        vertical -> if (crossing) cell.bottom else y
                        crossing -> cell.right
                        else -> x
                    }
                    for (gap in listOf(2.5, 3.0, 3.5)) {
                        val before = center - gap / 2
                        val after = center + gap / 2
                        val parts = if (vertical) {
                            listOf(rule.copy(y2 = before), rule.copy(y1 = after))
                        } else {
                            listOf(rule.copy(x2 = before), rule.copy(x1 = after))
                        }
                        val input = page.copy(lines = page.lines - rule + parts.reversed())
                        val sheet = RecoverySheet(input, 1, recovery) {}
                        val label = "$kind vertical=$vertical crossing=$crossing gap=$gap"
                        assertEquals(gap <= 3, rule in sheet.page.lines, label)
                        // Clipped at a crossing, a return divider still passes through the middle of both cells.
                        if (gap <= 3 || vertical && crossing && kind == examReturn) {
                            assertEquals(expected.lessons, parse(input, kind).lessons, label)
                            assertEquals(cell, sheet.grid.lessonBox(x, y), label)
                        } else if (vertical) {
                            val error = failure(input, kind, label)
                            assertEquals(Code.ambiguous to Stage.gridCell, error.code to error.stage, label)
                            assertEquals(Stage.gridCell, assertFailsWith<PDFParseError> { sheet.grid.lessonBox(x, y) }.stage)
                        } else if (crossing) {
                            if (kind == exam) assertEquals(expected.lessons, parse(input).lessons, label)
                            else assertEquals(Stage.classLabel, failure(input, kind, label).stage)
                        } else {
                            assertEquals(Stage.gridCell, assertFailsWith<PDFParseError> { sheet.grid.box(x, y) }.stage)
                            val stage = if (kind == exam) Stage.calendarDates else Stage.gridCell
                            assertEquals(stage, failure(input, kind, label).stage, label)
                        }
                        assertEquals(input, RecoverySheet(input, 1, RecoveryDocumentKind.timetable) {}.page)
                    }
                }
            }
        }
    }

    @Test
    fun specialRulesKeepSeparateBordersDashesAndOffsetStrokesApart() {
        val page = examPage(1)
        val strokes = listOf(
            PDFRule(100.0, 120.0, 119.0, 120.0), PDFRule(121.0, 120.0, 140.0, 120.0),
            PDFRule(119.0, 110.0, 119.0, 130.0), PDFRule(121.0, 110.0, 121.0, 130.0),
            PDFRule(100.0, 125.0, 120.0, 125.0), PDFRule(122.0, 125.5, 140.0, 125.5),
            PDFRule(100.0, 135.0, 103.0, 135.0), PDFRule(105.0, 135.0, 108.0, 135.0),
            PDFRule(110.0, 135.0, 113.0, 135.0),
            PDFRule(112.0, 140.0, 119.0, 140.0), PDFRule(121.0, 140.0, 128.0, 140.0),
        )
        val input = page.copy(lines = page.lines + strokes)
        assertEquals(input, input.withSpecialScheduleRules())
    }

    @Test
    fun returnDividersCountDistinctInkAndIgnoreShortMarksInJointLessons() {
        val page = returnPageWithSplitCell()
        val expected = parse(page, examReturn)
        val joint = expected.lesson("1_1", "2026-04-01", 5)
        assertEquals(5 to 6, joint.spanStart to joint.spanEnd)
        fun stroke(top: Double, bottom: Double) = PDFRule(340.0, top, 340.0, bottom)
        fun recovered(input: PDFPageLayout) =
            RecoverySheet(input, 1, RecoveryDocumentKind.`return`) {}.grid.lessonBox(312.0, 132.5)
        val stray = page.copy(lines = page.lines + stroke(129.0, 136.0) + stroke(129.0, 136.0))
        assertEquals(expected.lessons, parse(stray, examReturn).lessons)
        assertEquals(recovered(page), recovered(stray))
        for (pieces in listOf(
            listOf(stroke(120.0, 126.0), stroke(138.5, 145.0)),
            listOf(stroke(120.0, 127.0), stroke(138.0, 145.0)),
        )) {
            val input = page.copy(lines = page.lines + pieces)
            val error = failure(input, examReturn)
            assertEquals(Code.ambiguous to Stage.gridCell, error.code to error.stage)
            assertEquals(Stage.gridCell, assertFailsWith<PDFParseError> { recovered(input) }.stage)
        }
        // One stroke from the border through the middle separates the periods like a complete divider.
        val clipped = page.copy(lines = page.lines + stroke(120.0, 133.0))
        val complete = page.copy(lines = page.lines + stroke(120.0, 145.0))
        assertEquals(parse(complete, examReturn).lessons, parse(clipped, examReturn).lessons)
        assertEquals(340.0, recovered(clipped).right)
        assertEquals(recovered(complete), recovered(clipped))
    }

    @Test
    fun separateExamCellsUseOnlyThePrintedContinuousClock() {
        val times = listOf("8:10~8:55", "9:20~10:00", "10:15~10:55", "11:50~12:35", "13:20~14:05", "14:20~15:05")
        val pages = examPages(times = times, separateContinuousExam = true)
        val printed = parse(pages)
        val unprinted = parse(replacingFirstTime(pages, "", consecutive = true))
        for (analysis in listOf(printed, unprinted)) {
            val cells = analysis.lessons.filter { it.date == "2026-04-01" && it.className == "1_1" }
            assertEquals(listOf(2, 3), cells.map { it.period })
            assertTrue(cells.all { it.spanStart == it.period && it.spanEnd == it.period })
            assertEquals("10:15〜10:55", analysis.periodTime("2026-04-01", 3))
        }
        fun clock(analysis: SpecialScheduleAnalysis, periods: IntRange) =
            analysis.independentContinuousClock("2026-04-01", "1_1", periods, displayed = null)
        assertEquals(mapOf("2-3" to "09:20〜10:40"), printed.consecutiveTimes)
        assertTrue(printed.hasValidConsecutiveTimes)
        assertEquals("09:20〜10:40", clock(printed, 2..3))
        assertNull(clock(printed, 2..4))
        assertNull(clock(unprinted, 2..3))
        // The same lesson in a neighbouring period means the clock covers only a part of it.
        val neighbour = printed.lesson("1_1", "2026-04-01", 3).copy(period = 4, spanStart = 4, spanEnd = 4)
        assertNull(clock(printed.copy(lessons = printed.lessons + neighbour), 2..3))
        assertEquals(
            "09:20〜10:40", clock(printed.copy(lessons = printed.lessons + neighbour.copy(lines = listOf("架空別科目"))), 2..3),
        )
    }

    @Test
    fun invalidContinuousClocksAreDetected() {
        val analysis = parse(examPages())
        val invalid = listOf(
            "1-2" to "10:20〜08:50", "2-1" to "08:50〜10:20", "1-7" to "08:50〜10:20",
            "01-2" to "08:50〜10:20", "1-2" to "8:50〜10:20", "1" to "08:50〜10:20",
        )
        for ((key, clock) in invalid) {
            assertFalse(analysis.copy(consecutiveTimes = mapOf(key to clock)).hasValidConsecutiveTimes, "$key $clock")
        }
        assertTrue(analysis.copy(consecutiveTimes = null).hasValidConsecutiveTimes)
    }

    @Test
    fun repeatedLowerHeaderBandUsesItsOwnRule() {
        val original = parse(returnPageWithMergedClassHeader(includeHeadings = false), examReturn)
        for (scale in listOf(1.0, 1.3)) {
            val base = returnPageWithMergedClassHeader()
            val page = PDFPageLayout(
                width = 17 + base.width * scale, height = 9 + base.height * scale,
                glyphs = base.glyphs.map {
                    it.copy(
                        x = 17 + it.x * scale, y = 9 + it.y * scale,
                        width = it.width * scale, height = it.height * scale,
                    )
                },
                lines = base.lines.map {
                    PDFRule(17 + it.x1 * scale, 9 + it.y1 * scale, 17 + it.x2 * scale, 9 + it.y2 * scale)
                },
            )
            val result = parse(page, examReturn)
            assertEquals(original.lessons, result.lessons)
            assertEquals(original.coveredClasses, result.coveredClasses)
            assertEquals(original.periodTimes, result.periodTimes)
            val target = result.lessons.first { it.className == "1_1" && it.period == 4 }
            val snapshot = assertNotNull(geometry(page, target).snapshot)
            assertEquals(9 + 110 * scale, snapshot.firstClassCell.top, absoluteTolerance = 0.001)
            assertEquals(9 + 120 * scale, snapshot.contentTop, absoluteTolerance = 0.001)
            val headings = snapshot.periodHeadingIDs.toSet()
            assertTrue(headings.size > 40)
            assertTrue(snapshot.cells.flatMap { it.adoptedRows }.flatten().none { it in headings })
        }
    }

    @Test
    fun otherWordsAmongTheHeadingsOfPairedPeriodsAreNoLessons() {
        val original = parse(returnPageWithPairedHeadings(headings = false), examReturn)
        val page = returnPageWithPairedHeadings()
        assertEquals(original.lessons, parse(page, examReturn).lessons)
        // Recovery needs lessons with every role, so it reads another page with a band.
        val band = RecoveryFixtures.pages("return-header-band").single()
        val recovered = recover(band, examReturn).lessons
        assertEquals(5, recovered.size)
        val other = band.adding("架空中", 904.0, 128.0)
        assertEquals(recovered, recover(other, examReturn).lessons)
        assertEquals(parse(band, examReturn).lessons, parse(other, examReturn).lessons)
        // Text of two lines is no heading, so nothing of the band is dropped.
        val lesson = page.adding("架空教員", 390.0, 116.0, height = 3.0)
        val kept = parse(lesson, examReturn).lessons.filter { it.className == "1_1" && it.date == "2026-04-01" }
        assertTrue(kept.any { it.period == 7 && it.lines == listOf("架空中", "架空教員") })
        // Mostly other words are no heading band either.
        var words = returnPageWithPairedHeadings(headings = false)
        for (cell in 0 until 20) words = words.adding(if (cell % 5 == 0) "1ｺﾏ" else "架空中", 150.0 + cell * 80, 112.0, height = 3.0)
        assertEquals(original.lessons.size + 40, parse(words, examReturn).lessons.size)
    }

    @Test
    fun aBrokenHeadingSeparatorCannotMoveDownToTheNextCompleteLessonDivider() {
        val base = RecoveryFixtures.pages("return-header-band").single()
        val lines = base.lines.filterNot { it.horizontal && it.y1 == 140.0 } +
            PDFRule(140.0, 140.0, 220.0, 140.0) + PDFRule(260.0, 140.0, 1740.0, 140.0) +
            PDFRule(140.0, 151.0, 1740.0, 151.0)
        val page = base.copy(lines = lines, glyphs = base.glyphs.map {
            if (it.x > 140 && it.y in 143.0..155.0) it.copy(y = 152.0 + (it.y - 143.0) * 2 / 3, height = 3.0) else it
        }).adding("架空科目F", 222.0, 141.0, height = 2.0)
            .adding("架空教員F", 222.0, 144.0, height = 2.0)
            .adding("架空室F", 222.0, 147.0, height = 2.0)
        val expected = listOf(
            "2026-04-01 1_1 3 F", "2026-04-01 1_1 5 D", "2026-04-01 1_1 6 D",
            "2026-04-01 2_ES 1 A", "2026-04-02 1_1 5 E", "2026-04-02 1_1 6 E",
        )
        val acrossLabel = page.copy(lines = lines.map { if (it.horizontal && it.y1 == 151.0) it.copy(x1 = 110.0) else it })
        for (input in listOf(page, acrossLabel)) {
            for (result in listOf(parse(input, examReturn), recover(input, examReturn))) {
                assertEquals(17, result.coveredClasses.size)
                assertEquals((1..8).toSet(), result.periodTimes.keys)
                assertEquals(expected, result.lessons.map {
                    val code = it.lines.first().last()
                    assertEquals(listOf("架空科目$code", "架空教員$code", "架空室$code"), it.lines)
                    "${it.date} ${it.className} ${it.period} $code"
                }.sorted())
            }
        }
    }

    @Test
    fun aSeparatorDrawnInTouchingPartsStillEndsTheHeadings() {
        val original = parse(returnPageWithMergedClassHeader(includeHeadings = false), examReturn)
        val page = returnPageWithMergedClassHeader()
        val separator = page.lines.single { it.horizontal && it.y1 == 120.0 }
        val parts = (0 until 5).map { separator.copy(x1 = 140.0 + it * 320, x2 = 460.0 + it * 320) }
        assertEquals(original.lessons, parse(page.copy(lines = page.lines - separator + parts.reversed()), examReturn).lessons)
    }

    @Test
    fun singleDayPeriodWordAndPartialSeparatorDoNotMoveTheBodyBoundary() {
        val pages = listOf(
            returnPageWithMergedClassHeader(repeatedDays = false),
            returnPageWithMergedClassHeader(separator = 140.0..460.0),
            returnPageWithMergedClassHeader(separator = 152.0..1712.0),
        )
        for (page in pages) {
            val result = parse(page, examReturn)
            assertTrue(result.lessons.any { "3ｺﾏ" in it.lines })
            val target = result.lessons.first { it.className == "1_1" && it.period == 3 }
            assertEquals(110.0, geometry(page, target).snapshot?.contentTop)
        }
    }

    @Test
    fun returnColumnHeadingsAreExcludedWithoutChangingLessonFields() {
        val original = parse(returnPageWithColumnHeadings(includeHeadings = false), examReturn)
        for (text in listOf("4ｺﾏ", "４コマ", "4コマ目")) {
            val page = returnPageWithColumnHeadings(text)
            val rawBox = PDF239Grid(page).box(270.0, 132.0)
            assertEquals(110.0, rawBox.top)
            assertTrue(text in PDF239Grid(page).timetableText(rawBox).first())
            val result = parse(page, examReturn)
            assertEquals(original.lessons, result.lessons)
            assertEquals(original.scopes, result.scopes)
            assertEquals(original.periodTimes, result.periodTimes)
            assertEquals(listOf("架空科目L", "架空教員L", "架空教室L"), result.lesson("1_1", "2026-04-01", 4).lines)
            assertNull(result.recovery)
        }
    }

    @Test
    fun matchingPeriodWordsInsideTheClassTableAreRetained() {
        for (text in listOf("4ｺﾏ", "４コマ", "架空4コマ科目")) {
            val base = returnPageWithSplitCell()
            val glyph = PDFGlyph(text = text, x = 265.0, y = 210.0, width = 28.0, height = 6.0)
            val result = parse(base.copy(glyphs = base.glyphs + glyph), examReturn)
            assertEquals(listOf(text), result.lesson("2_CN", "2026-04-01", 4).lines)
        }
    }

    @Test
    fun eightCellLinesAndUnknownDepartmentAreRetained() {
        val pages = examPages().toMutableList()
        pages[0] = pages[0].withoutGlyphs { it.x >= 100 && it.x < 140 && it.y >= 110 && it.y < 150 }
        for (row in 0 until 8) {
            pages[0] = pages[0].adding(
                "架空行$row", 106.0, 112.0 + row * 4, height = 2.0, line = 1000 + row, order = 10000 + row * 100,
            )
        }
        // 3-ES -> 3-XX is syntactically valid; only the count and uniqueness are checked.
        pages[2] = pages[2].copy(
            glyphs = pages[2].glyphs.map { if (it.y == 70.0 && it.x in listOf(448.0, 452.0)) it.copy(text = "X") else it },
        )
        val result = parse(pages)
        assertEquals((0 until 8).map { "架空行$it" }, result.lesson("1_1", "2026-04-01", 1).lines)
        assertEquals(17, result.coveredClasses.size)
        assertTrue("3_XX" in result.coveredClasses)
        assertFalse("3_ES" in result.coveredClasses)
        val ninth = PDFGlyph("架空行8", 106.0, 146.0, 15.0, 1.0, sourceLine = 1008, sourceOrder = 10800)
        pages[0] = pages[0].copy(glyphs = pages[0].glyphs + ninth)
        assertEquals(Stage.lessonLines, failure(pages).stage)
    }

    @Test
    fun overlappingPeriodTimesAndUnsortedReturnDatesAreRetained() {
        val times = listOf("9:00~10:00", "9:30~10:30", "10:50~11:35", "11:50~12:35", "13:20~14:05", "14:20~15:05")
        val result = parse(examPages(times = times))
        assertEquals("09:00〜10:00", result.periodTimes[1])
        assertEquals("09:30〜10:30", result.periodTimes[2])
        assertEquals(17, result.coveredClasses.size)
        val returned = parse(returnPageWithSplitCell(dateDays = listOf(2, 1, 3, 4, 5)), examReturn)
        assertEquals((1..5).map { "2026-04-0$it" }, returned.coveredDates)
    }

    @Test
    fun unevenReturnGradeBandsBindTheLastDepartmentAndBothAdvancedRows() {
        val result = parse(returnPageWithUnevenGradeBands(), examReturn)
        assertEquals(17, result.coveredClasses.size)
        assertTrue(result.validScopes)
        for ((name, subject) in listOf("5_IT" to "架空科目甲", "AI_1" to "架空科目乙", "AI_2" to "架空科目丙")) {
            assertEquals(subject, result.lesson(name, "2026-04-01", 1).subject)
        }
    }

    @Test
    fun partiallyMergedReturnGradeCannotClaimAClassAcrossItsBorder() {
        val page = returnPageWithUnevenGradeBands()
        val error = failure(page.copy(lines = page.lines + PDFRule(0.0, 495.0, 100.0, 495.0)), examReturn)
        assertEquals(Stage.gradeLabel, error.stage)
        assertEquals(Branch.b436, error.branch)
    }

    @Test
    fun samePDFIsReadAgainOnlyAfterAParserUpdate() {
        val current = SpecialScheduleAnalysis.parserVersion
        val failure = PDFParseError(Code.ambiguous, page = 1, stage = Stage.duplicateClass, branch = Branch.b427)
        fun needed(analysisVersion: Int, attemptVersion: Int?) = PDFParseAttempt.needsAnalysis(
            digest = "fixture", parserVersion = current, analysisDigest = "fixture", analysisVersion = analysisVersion,
            attemptDigest = "fixture".takeIf { attemptVersion != null },
            failure = failure.takeIf { attemptVersion != null }, attemptVersion = attemptVersion,
        )
        assertTrue(needed(analysisVersion = 34, attemptVersion = 35))
        assertTrue(needed(analysisVersion = 36, attemptVersion = null))
        assertTrue(needed(analysisVersion = 40, attemptVersion = null))
        assertFalse(needed(analysisVersion = 34, attemptVersion = current))
        assertFalse(needed(analysisVersion = current, attemptVersion = null))
    }

    /** Stretch one row into two parts, moving only its class label when requested. */
    private fun returnPageWithDividedClassCell(
        labelBelow: Boolean, complete: Boolean = true, fullWidth: Boolean = false, row: Int = 13,
        interruption: Double = 0.5,
    ): PDFPageLayout {
        val base = returnPageWithSplitCell()
        val top = 120.0 + row * 25
        val divider = top + 25
        fun stretch(y: Double) = if (y >= divider) y + 25 else y
        val moved = base.copy(
            glyphs = base.glyphs.map {
                val belowLabel = labelBelow && it.x in 110.0..139.0 && it.y == top + 12
                it.copy(y = if (belowLabel) it.y + 25 else stretch(it.y))
            },
            lines = base.lines.map { it.copy(y1 = stretch(it.y1), y2 = stretch(it.y2)) }
                .flatMap { rule ->
                    if (!rule.horizontal || rule.y1 != (if (labelBelow) top else top + 50)) return@flatMap listOf(rule)
                    // The border is interrupted between the days, as in real exports.
                    listOf(rule.copy(x2 = 460 - interruption), rule.copy(x1 = if (complete) 460 + interruption else 500.0))
                },
        )
        val rule = PDFRule(110.0, divider, if (fullWidth) 1740.0 else 180.0, divider)
        return moved.copy(lines = moved.lines + rule)
            .adding("架空上段科目", 142.0, top + 5, step = 3.0, height = 4.0)
            .adding("架空下段科目", 142.0, divider + 5, step = 3.0, height = 4.0)
    }

    @Test
    fun dividedReturnRowsKeepEveryPeriodIncludingTheLastClass() {
        val usual = parse(returnPageWithSplitCell(), examReturn)
        for ((row, below) in listOf(13 to false, 13 to true, 16 to false)) {
            val page = returnPageWithDividedClassCell(below, row = row, interruption = 2.0)
            val variants = if (row == 16) listOf(page, page.copy(lines = page.lines + PDFRule(110.0, 548.0, 180.0, 548.0)))
                else listOf(page)
            for (variant in variants) {
                val result = parse(variant, examReturn)
                val group = if (row == 13) "5_ES" else usual.coveredClasses.last()
                val added = listOf("架空上段科目", "架空下段科目").map {
                    SpecialScheduleLesson("2026-04-01", group, 1, 1, 1, "07:00〜07:40", listOf(it), 1)
                }
                assertEquals(added, result.lessons.filter { it.subject.endsWith("段科目") })
                assertEquals(usual.lessons, result.lessons.filterNot { it.subject.endsWith("段科目") })
                assertEquals(17, result.coveredClasses.size)
                assertEquals(usual.coveredClasses, result.coveredClasses)
                assertEquals(8, result.periodTimes.size)
                assertEquals(usual.periodTimes, result.periodTimes)
                assertTrue(result.validScopes)
            }
        }
    }

    @Test
    fun aFullWidthDividerKeepsBothLessonsInsideTheGradeCell() {
        val original = parse(returnPageWithSplitCell(), examReturn)
        assertEquals(7, original.lessons.size)
        for ((row, name) in listOf(0 to "1_1", 13 to "5_ES", 16 to "AI_2")) {
            for (below in listOf(false, true)) {
                val page = returnPageWithDividedClassCell(below, fullWidth = true, row = row)
                val result = parse(page, examReturn)
                assertEquals((1..8).toSet(), result.periodTimes.keys)
                assertEquals(original.coveredClasses, result.coveredClasses)
                assertEquals(original.coveredDates, result.coveredDates)
                val (added, unchanged) = result.lessons.partition {
                    it.className == name && it.date == "2026-04-01" && it.period == 1
                }
                assertEquals(original.lessons, unchanged)
                assertEquals(listOf(listOf("架空上段科目"), listOf("架空下段科目")), added.map { it.lines })
                assertTrue(added.all { it.spanStart == 1 && it.spanEnd == 1 && it.timeRange == result.periodTimes[1] })

                val broken = returnPageWithDividedClassCell(below, complete = false, fullWidth = true, row = row)
                val error = failure(broken, examReturn)
                assertEquals(Code.ambiguous to Stage.classLabel, error.code to error.stage)
            }
        }
    }

    @Test
    fun unassignedReturnLessonsCannotDisappearFromTheMiddleOrEnd() {
        for ((row, below) in listOf(13 to false, 13 to true, 16 to false)) {
            val page = returnPageWithDividedClassCell(below, complete = false, row = row, interruption = 2.0)
            val error = failure(page, examReturn, "row=$row below=$below")
            assertEquals(Code.ambiguous, error.code)
            assertEquals(Stage.classLabel, error.stage)
            assertEquals(1, error.page)
            assertEquals(Branch.b399, error.branch)
            assertFailsWith<PDFParseError> {
                RecoveryDocumentBuilder.build(listOf(page), examReturn.recoveryKind, RecoveryFixtures.digest)
            }
        }
    }

    @Test
    fun textInTheHeadingsDoesNotRejectThePage() {
        val page = returnPageWithSplitCell()
        val expected = parse(page, examReturn)
        for (text in listOf("8:50~9:40", "備考")) {
            assertEquals(expected.lessons, parse(page.adding(text, 230.0, 112.0, height = 4.0), examReturn).lessons, text)
        }
    }

    @Test
    fun anUnnamedLessonRowWithItsOwnGradeBordersIsAmbiguous() {
        for (row in listOf(0, 13, 16)) {
            for (below in listOf(false, true)) {
                val page = returnPageWithDividedClassCell(below, fullWidth = true, row = row)
                val divider = 145.0 + row * 25
                val separate = page.copy(
                    lines = page.lines + PDFRule(0.0, divider, 110.0, divider),
                    glyphs = page.glyphs.map {
                        if (below && it.x < 110 && it.y == divider - 13) it.copy(y = it.y + 25) else it
                    },
                )
                val error = failure(separate, examReturn)
                assertEquals(Code.ambiguous to Stage.classLabel, error.code to error.stage)
            }
        }
    }

    private fun returnWithoutLowerLesson() = returnPageWithDividedClassCell(false, complete = false, interruption = 2.0)
        .withoutGlyphs { it.x >= 142 && it.y == 475.0 }

    @Test
    fun incompleteBorderWithNoLostLessonKeepsBothOwnersOfASharedLesson() {
        val usual = parse(returnPageWithSplitCell(), examReturn)
        val page = returnWithoutLowerLesson().adding("合", 470.0, 480.0, step = 4.0).adding("注", 1760.0, 475.0, step = 4.0)
        val result = parse(page, examReturn)
        val extra = listOf(
            SpecialScheduleLesson("2026-04-01", "5_ES", 1, 1, 1, "07:00〜07:40", listOf("架空上段科目"), 1),
            SpecialScheduleLesson("2026-04-02", "5_ES", 1, 1, 1, "08:50〜09:35", listOf("合"), 1),
            SpecialScheduleLesson("2026-04-02", "5_IT", 1, 1, 1, "08:50〜09:35", listOf("合"), 1),
        )
        assertEquals(extra, result.lessons.filter { it !in usual.lessons })
        assertEquals(usual.lessons, result.lessons.filterNot { it in extra })
        assertEquals(usual.coveredClasses, result.coveredClasses)
        assertEquals(usual.periodTimes, result.periodTimes)
    }

    @Test
    fun mergedLessonWithAnUncertainOwnerIsRejectedAtEveryVerticalPosition() {
        val base = returnWithoutLowerLesson()
        val page = base.copy(lines = base.lines + PDFRule(460.0, 470.0, 500.0, 470.0))
        for (y in listOf(480.0, 493.0, 505.0)) {
            val error = failure(page.adding("合", 470.0, y, step = 4.0), examReturn)
            assertEquals(Code.ambiguous, error.code)
            assertEquals(Stage.classLabel, error.stage)
            assertEquals(Branch.b399, error.branch)
        }
        val usual = parse(returnPageWithSplitCell(), examReturn)
        assertEquals(usual.lessons + SpecialScheduleLesson(
            "2026-04-01", "5_ES", 1, 1, 1, "07:00〜07:40", listOf("架空上段科目"), 1,
        ), parse(base, examReturn).lessons.sortedBy { it.subject == "架空上段科目" })
    }

    @Test
    fun notesAndRulesBeyondTheLastReturnRowDoNotExtendIt() {
        val base = returnPageWithSplitCell()
        val usual = parse(base, examReturn)
        for ((bottom, y) in listOf(545.5 to 740.0, 570.0 to 570.0)) {
            val lines = base.lines.map { if (it.vertical) it.copy(y2 = bottom) else it }
            val page = base.copy(lines = lines + PDFRule(0.0, y, 1740.0, y))
            val input = if (y == bottom) page.adding("注", 120.0, 555.0, step = 4.0).adding("注", 230.0, 555.0, step = 4.0) else page
            val result = parse(input, examReturn)
            assertEquals(usual.lessons, result.lessons)
            assertEquals(usual.coveredClasses, result.coveredClasses)
            assertEquals(usual.periodTimes, result.periodTimes)
        }
    }

    @Test
    fun aGradeSpanningBothLabelsCannotResolveAnOccupiedGap() {
        val page = returnPageWithDividedClassCell(labelBelow = false, fullWidth = true)
        // Merge the grade across all three classes, leaving the unnamed part empty.
        val empty = page.withoutGlyphs { it.y == 475.0 }.copy(lines = page.lines.map {
            if (it.horizontal && it.x1 == 0.0 && it.y1 in listOf(445.0, 495.0)) it.copy(x1 = 110.0) else it
        })
        val result = parse(empty, examReturn)
        assertEquals((1..8).toSet(), result.periodTimes.keys)
        assertEquals(8, result.lessons.size)
        assertEquals(listOf("架空上段科目"), result.lesson("5_ES", "2026-04-01", 1).lines)
        val error = failure(empty.adding("架空末尾", 1720.0, 475.0), examReturn)
        assertEquals(Code.ambiguous to Stage.classLabel, error.code to error.stage)
    }

    @Test
    fun firstDividedClassStartsAtTheCompleteBorderBelowTheHeading() {
        val base = returnPageWithSplitCell()
        val page = base.copy(lines = base.lines + PDFRule(110.0, 130.0, 180.0, 130.0))
            .adding("架空上段", 150.0, 122.0).adding("架空下段", 150.0, 135.0)
        val result = parse(page, examReturn)
        val first = result.lessons.filter { it.className == "1_1" && it.date == "2026-04-01" && it.period == 1 }
        assertEquals(listOf("架空上段", "架空下段"), first.map { it.subject })
        assertEquals(120.0, geometry(page, first.first()).snapshot?.contentTop)

        val incomplete = page.copy(lines = page.lines.map {
            if (it.horizontal && it.y1 == 120.0) it.copy(x2 = 460.0) else it
        })
        assertEquals(Stage.classLabel, failure(incomplete, examReturn).stage)
    }

    @Test
    fun dividedFirstClassStopsAtTheGradeBorderBelowPartialHeadings() {
        val base = returnPageWithColumnHeadings()
        val page = base.copy(lines = base.lines + PDFRule(110.0, 130.0, 180.0, 130.0))
            .adding("架空上段", 150.0, 122.0).adding("架空下段", 150.0, 135.0)
        val result = parse(page, examReturn)
        val first = result.lessons.filter { it.className == "1_1" && it.date == "2026-04-01" }
        assertEquals(listOf("架空上段", "架空下段"), first.filter { it.period == 1 }.map { it.subject })
        assertTrue(first.none { it.period == 3 })
        assertEquals(listOf("架空科目L", "架空教員L", "架空教室L"), first.single { it.period == 4 }.lines)

        for (y in listOf(110.0, 130.0)) {
            val extended = page.copy(lines = page.lines + PDFRule(0.0, y, 110.0, y))
            assertEquals(result.lessons, parse(extended, examReturn).lessons)
        }
        val conflicting = page.copy(lines = page.lines + PDFRule(0.0, 125.0, 100.0, 125.0))
        assertEquals(Code.ambiguous, failure(conflicting, examReturn).code)
    }

    @Test
    fun blankPartOfADividedClassCellBelongsToTheSameClass() {
        for (labelBelow in listOf(false, true)) {
            val result = parse(returnPageWithDividedClassCell(labelBelow), examReturn)
            val subjects = result.lessons.filter { it.subject.startsWith("架空上段") || it.subject.startsWith("架空下段") }
            assertEquals(
                listOf("5_ES" to "架空上段科目", "5_ES" to "架空下段科目"), subjects.map { it.className to it.subject }, "$labelBelow",
            )
            assertEquals(17, result.coveredClasses.size)
            assertTrue(result.validScopes)
        }
    }

    @Test
    fun blankClassCellWithoutACompleteBorderIsAmbiguous() {
        val error = failure(returnPageWithDividedClassCell(labelBelow = false, complete = false), examReturn)
        assertEquals(Stage.classLabel, error.stage)
        assertEquals(Code.ambiguous, error.code)
    }

    @Test
    fun returnScheduleTreatsHorizontallyDividedCellAsTwoLessons() {
        val result = parse(returnPageWithSplitCell(), examReturn)
        val divided = result.lessons.filter { it.className == "3_IT" && it.date == "2026-04-01" && it.period == 3 }
        assertEquals(setOf("架空科目A" to "架空教員A", "架空科目B" to "架空教員B"), divided.map { it.subject to it.teacher }.toSet())
        assertTrue(divided.all { it.room.isEmpty() })
        assertEquals("11:10〜11:50", result.periodTime("2026-04-01", 6))
        assertEquals("09:35〜10:20", result.periodTime("2026-04-02", 2))
        assertEquals("13:35〜14:20", result.periodTime("2026-04-02", 6))
        assertNull(result.periodTime("2026-04-02", 9))
        assertNull(result.periodTime("2026-04-06", 1))
        assertEquals("09:35〜10:20", result.lesson("3_IT", "2026-04-02", 2).timeRange)
        for ((date, clock) in listOf("2026-04-01" to "10:30〜11:50", "2026-04-02" to "12:50〜14:20")) {
            assertEquals(listOf(clock, clock), listOf(5, 6).map { result.lesson("1_1", date, it).timeRange })
        }
        val oldSingle = SpecialScheduleLesson(
            date = "2026-04-02", className = "3_IT", period = 6, spanStart = 6, spanEnd = 6,
            timeRange = "11:10〜11:50", lines = listOf("架空科目F"), page = 1,
        )
        // A recorded source range remains authoritative even on a later sorted date.
        assertEquals("11:10〜11:50", result.timeRange(oldSingle))
        assertEquals("12:50〜14:20", result.timeRange(oldSingle.copy(period = 5, spanStart = 5, timeRange = null)))
    }

    @Test
    fun returnClockDateIsTheFirstPrintedColumn() {
        for (order in listOf(listOf(1, 2, 3, 4, 5), listOf(2, 1, 3, 4, 5))) {
            val result = parse(returnPageWithSplitCell(dateDays = order), examReturn)
            val restored = Json.decodeFromString<SpecialScheduleAnalysis>(Json.encodeToString(result))
            assertEquals(result, restored)
            assertEquals("2026-04-0${order[0]}", restored.dedicatedTimeDate)
            for (day in 1..5) {
                val expected = if (day == order[0]) "07:00〜07:40" else "08:50〜09:35"
                assertEquals(expected, restored.periodTime("2026-04-0$day", 1))
            }
            // An old record without the first column cannot show any time.
            assertNull(restored.copy(dedicatedTimeDate = null).periodTime("2026-04-01", 1))
        }
    }

    @Test
    fun examParsesDatesClassesFieldsAndDocumentTimes() {
        val result = parse(examPages(mergedFirstTwo = true))
        assertEquals(86, result.lessons.size)
        assertEquals(5, result.coveredDates.size)
        assertEquals(17, result.coveredClasses.size)
        assertEquals(2026, result.schoolYear)
        assertEquals("14:20〜15:05", result.periodTimes[6])
        val lesson = result.lesson("1_1", "2026-04-01", 1)
        assertEquals(listOf("架空科目A", "架空教員A", "架空教室A"), listOf(lesson.subject, lesson.teacher, lesson.room))
        assertEquals("08:50〜10:20", lesson.timeRange)
    }

    @Test
    fun incompleteTimesAreRejected() {
        val pages = examPages().map { page -> page.withoutGlyphs { it.y == 545.0 } }
        assertEquals(Branch.b405, failure(pages).branch)
    }

    @Test
    fun returnPositionsExportUsesExactRowsAndContainsOnlyNumbers() {
        val page = returnPageWithColumnHeadings()
        val lesson = parse(page, examReturn).lessons.first { it.className == "1_1" && it.period == 4 }
        val recorder = geometry(page, lesson)
        val snapshot = assertNotNull(recorder.snapshot)
        assertEquals(1, snapshot.classRow)
        assertEquals(120.0, snapshot.contentTop)
        val cell = snapshot.cells.first()
        assertTrue(cell.original.top < cell.content.top)
        assertEquals(120.0, cell.content.top)
        val ids = cell.adoptedRows.flatten()
        assertTrue(ids.isNotEmpty())
        assertEquals(ids.size, ids.toSet().size)
        assertTrue(snapshot.contextGlyphs.map { it.id }.containsAll(ids))
        assertFalse(snapshot.limited)
        val body = assertNotNull(recorder.report()).substringAfter("\n")
        val values = body.replace(Regex("\"[A-Za-z0-9]+\":"), "")
        assertFalse('"' in values, "A text value was serialized")
    }

    @Test
    fun firstYearMovesOnlyTheLessonAndKeepsSeventeenSourceClasses() {
        for ((kind, pages) in listOf(exam to examPages(), examReturn to listOf(returnPageWithSplitCell()))) {
            val analysis = parse(pages, kind)
            val original = analysis.lessons.first { it.className == "1_1" }
            val marked = original.copy(lines = listOf("架空科目（CN）", "架空教員IT", "架空教室ES"))
            val assigned = PDFClassAssignment.assign(marked)
            assertEquals("1_CN" to "1_1", assigned.className to assigned.sourceClassName)
            assertEquals(marked.lines, assigned.lines)
            assertEquals(assigned, PDFClassAssignment.assign(assigned))
            val moved = analysis.copy(lessons = listOf(assigned))
            assertTrue(moved.validScopes)
            assertEquals(17, moved.coveredClasses.size)
            assertTrue(moved.applies(original.date, "1_CN"))
            assertFalse(moved.copy(version = 30).applies(original.date, "1_CN"))
            assertNotNull(moved.timeRange(assigned))
        }
    }

    @Test
    fun boxesOutsideThePageLimitsAreRejected() {
        val page = flexibleExamPage(listOf("2-CN"), listOf(1))
        assertEquals(Code.limit, failure(page.copy(width = 5001.0)).code)
        assertEquals(Code.limit, failure(page.copy(glyphs = page.glyphs.map { it.copy(x = Double.NaN) })).code)
        assertEquals(Branch.b396, failure(emptyList()).branch)
        assertEquals(Branch.b396, failure(List(2) { returnPageWithSplitCell() }, examReturn).branch)
        assertEquals(Branch.b394, failure(returnPageWithSplitCell(), exam).branch)
    }
}
