package jp.n624.takupoke.core.timetable

import java.time.Instant
import java.time.LocalDate
import jp.n624.takupoke.core.changes.ChangeAnalysis
import jp.n624.takupoke.core.changes.ChangeNormalizer
import jp.n624.takupoke.core.changes.ChangeUnresolvedTargets
import jp.n624.takupoke.core.changes.RetainedChangeEdition
import jp.n624.takupoke.core.changes.retainLastKnown
import jp.n624.takupoke.core.changes.ScheduleChange
import jp.n624.takupoke.core.changes.changePeriod
import jp.n624.takupoke.core.common.SchoolDateRange
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.pdf.PDFAnalysis
import jp.n624.takupoke.core.pdf.PDFEventClassification
import jp.n624.takupoke.core.pdf.PDFEventClassification.EventType
import jp.n624.takupoke.core.pdf.PDFLesson
import jp.n624.takupoke.core.pdf.PDFSchoolEvent
import jp.n624.takupoke.core.special.SpecialScheduleAnalysis
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.special.SpecialScheduleLesson
import jp.n624.takupoke.core.special.TimetableDisplayText
import jp.n624.takupoke.core.special.TimetableLessonNames
import jp.n624.takupoke.core.timetable.TimetableSchedule.GridBlock
import jp.n624.takupoke.core.timetable.TimetableSchedule.GridBlock.Content
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ParsedScheduleTest {
    private val day = LocalDate.of(2032, 4, 5)
    private val name = "1_A"
    private val subject = "架空科目A"
    private fun lesson(p: Int, title: String = subject) =
        PDFLesson(name, 1, p, TimetableLessonNames(title, "架空教員A", "架空教室A"), title, 1)
    private val pdf = PDFAnalysis(
        kind = MaterialKind.timetable, sourceDigest = "x", sourceName = "架空.pdf", parsedAt = Instant.EPOCH,
        schoolYear = 2032, term = "前期", lessons = listOf(lesson(1), lesson(2)), events = emptyList(), notices = emptyList(),
    )
    private fun row(p: String, note: String = "", after: String = "架空科目B") =
        ScheduleChange(day.toString(), name, p, subject, after, "", "", note, "", "")
    private fun changes(rows: List<ScheduleChange>) =
        ChangeAnalysis(sourceDigest = "x", sourceName = "架空.xlsx", parsedAt = Instant.EPOCH, records = rows)
    private val hidden = row("1,2", "休講", "").copy(beforeSubject = "留架空科目B")
    private val makeup = row("1,2", "補講")
    private val cancelled = row("1", "休講", "")
    private fun schedule(rows: List<ScheduleChange>, events: PDFAnalysis? = null, special: List<SpecialScheduleAnalysis> = emptyList()) =
        TimetableDaySchedule(pdf, changes(rows), events, special, true)

    @Test
    fun hiddenCancellationPreservesOrdinaryLessonsAndClocksAcrossWeeks() {
        val rule: InternationalStudentRule = { value, cls, _ -> value == "架空科目C" && cls == name }
        for ((change, match) in listOf(hidden to null, hidden.copy(beforeSubject = "架空科目C") to rule)) {
            val read = schedule(listOf(change))
            for (date in listOf(day, day.plusWeeks(1))) {
                val card = read.blocks(date, name, false, match).single()
                assertEquals(1 to 2, card.startPeriod to card.endPeriod)
                assertEquals(Content.Normal(lesson(1)), card.content)
                assertEquals("08:50〜10:20", read.cardTime(card, date, name))
                assertEquals("08:50〜09:35", read.commonPeriodTime(1, listOf(date), listOf(name), false, match))
            }
            assertEquals(Content.Change(change), read.blocks(day, name, true, match).single().content)
            assertEquals(listOf(change), read.sourceIndex.slot(day, 1, name, true).changes)
        }
    }

    @Test
    fun hiddenCancellationCannotSupplyLessonsToSpecialBlanks() {
        for (kind in SpecialScheduleKind.entries) {
            val clock = "09:00〜09:40"
            val item = SpecialScheduleLesson(day.toString(), name, 1, 1, 1, clock, listOf("架空科目E"), 1)
            val table = SpecialScheduleAnalysis(
                kind = kind, sourceDigest = "x", sourceName = "架空.pdf", parsedAt = Instant.EPOCH, schoolYear = 2032,
                coveredDates = listOf(day.toString()), coveredClasses = listOf(name), periodTimes = mapOf(1 to clock),
                dedicatedTimeDate = day.toString(), lessons = listOf(item),
            )
            val read = schedule(listOf(hidden), special = listOf(table))
            val card = read.blocks(day, name, false).single()
            assertEquals(1 to 1, card.startPeriod to card.endPeriod)
            val actual = (card.content as Content.Special).item
            assertEquals(kind, actual.kind)
            assertEquals(item, actual.lesson)
            assertEquals(clock, read.commonPeriodTime(1, listOf(day), listOf(name), false))
            assertNull(read.commonPeriodTime(2, listOf(day), listOf(name), false))
        }
    }

    @Test
    fun hiddenWeekendCancellationDoesNotHideAWeekdayOverride() {
        val saturday = day.plusDays(5)
        val records = listOf(hidden.copy(changeDate = saturday.toString()))
        val event = PDFSchoolEvent(
            saturday.toString(), "全クラス", "架空行事", 0, apiTag = "曜日振替",
            classification = PDFEventClassification(PDFEventClassification.EventType.weekdayOverride, 1),
        )
        val events = pdf.copy(kind = MaterialKind.events, term = null, lessons = emptyList(), events = listOf(event))
        fun shown(source: PDFAnalysis?) = TimetableSchedule.displayedDays(day, listOf(name), pdf, changes(records), source, true, false)
        assertTrue(saturday in shown(events))
        assertFalse(saturday in shown(null))
        val card = schedule(records, events).blocks(saturday, name, false).single()
        assertEquals(Content.Normal(lesson(1)), card.content)
        assertEquals(1 to 2, card.startPeriod to card.endPeriod)
    }

    @Test
    fun dateRangesKeepPastRowsInTheOriginalAnalysis() {
        val rows = listOf(4, 6, 12).map { row("1").copy(changeDate = day.withDayOfMonth(it).toString()) }
        val analysis = changes(rows)
        fun select(range: ChangeRange) = TimetableSchedule.changes(analysis, name, range, day.plusDays(1), day)
        assertEquals(rows.drop(1), select(ChangeRange.today))
        assertEquals(listOf(rows[1]), select(ChangeRange.week))
        assertEquals(rows, select(ChangeRange.all))
        assertEquals(rows, analysis.records)
    }

    @Test
    fun periodSpellingsKeepSourceOrderButDisplaySortedNumbers() {
        for ((notation, values) in mapOf(
            "1" to listOf(1), "1,2" to listOf(1, 2), "1, 2" to listOf(1, 2), "１～２" to listOf(1, 2),
            "1〜2" to listOf(1, 2), "1〜4" to (1..4).toList(), "1,3" to listOf(1, 3), "3,1" to listOf(3, 1),
            "2,1" to listOf(2, 1), "１・３限" to listOf(1, 3), "1限、3限" to listOf(1, 3), "8,9" to listOf(8, 9),
            "7〜9" to listOf(7, 8, 9), "10,11,12" to listOf(10, 11, 12),
        )) {
            val change = row(notation)
            assertEquals(values, change.detailPeriods)
            assertEquals(values.sorted().joinToString("・") + "限", change.displayPeriod)
            assertEquals(notation, change.period)
        }
        for (bad in listOf("13", "11〜13", "1,", "架空の時間")) {
            assertNull(row(bad).detailPeriods)
            assertEquals(if (bad == "13") "13限" else bad, row(bad).displayPeriod)
        }
        assertEquals("記載なし", row("").displayPeriod)
        assertEquals("5・6限", TimetableDisplayText.changePeriod(row("5,6")))
    }

    @Test
    fun aReplacementRetainsBothOriginalLessonsAndItsExactNotation() {
        val change = row("1, 2").copy(beforeSubject = "別の記載")
        val read = schedule(listOf(change))
        for (p in 1..2) {
            val base = read.sourceIndex.slot(day, p, name, false)
            val merged = read.sourceIndex.slot(day, p, name, true)
            assertEquals(listOf(lesson(p)), base.displayedLessons)
            assertEquals(base.displayedLessons, merged.baseLessons)
            assertTrue(merged.displayedLessons.isEmpty())
            assertEquals(listOf(change), merged.changes)
        }
        val card = read.blocks(day, name, false).single()
        assertEquals(1 to 2, card.startPeriod to card.endPeriod)
        assertEquals(Content.Change(change), card.content)
    }

    @Test
    fun priorityUsesOnlyVisibleRowsAndRetainsEveryAlternative() {
        assertEquals("補講", makeup.cardKindLabel)
        assertEquals("休講", cancelled.cardKindLabel)
        assertEquals("変更", row("1", "連絡").cardKindLabel)
        assertTrue(cancelled.isCancellation)
        assertTrue(row("1", " 補講 ").isMakeup)
        val both = cancelled.copy(period = "1,2")
        for (rows in listOf(
            listOf(makeup, cancelled), listOf(cancelled, makeup), listOf(both, hidden), listOf(hidden, both),
            listOf(makeup, hidden), listOf(hidden, makeup), listOf(makeup, both, hidden), listOf(both, hidden.copy(note = "補講")),
        )) {
            val read = schedule(rows)
            val card = read.blocks(day, name, false).single()
            assertEquals(Content.Change(if (makeup in rows) makeup else both), card.content)
            assertEquals(1 to 2, card.startPeriod to card.endPeriod)
            assertEquals(rows, read.sourceIndex.slot(day, 1, name, true).changes)
        }
        val later = row("1", "変更", "架空科目C")
        assertEquals(later, TimetableSchedule.effectiveChange(listOf(cancelled, later)))
        assertEquals(cancelled, TimetableSchedule.effectiveChange(listOf(later, cancelled)))
        assertNull(TimetableSchedule.effectiveChange(emptyList()))
        val second = later.copy(period = "2", note = "補講")
        val split = schedule(listOf(makeup, second)).blocks(day, name, false)
        assertEquals(listOf(1 to 1, 2 to 2), split.map { it.startPeriod to it.endPeriod })
        assertEquals(listOf(Content.Change(makeup), Content.Change(second)), split.map { it.content })
    }

    @Test
    fun lanesAreReusedAfterTheLastOccupiedPeriod() {
        val blocks = listOf(GridBlock(1, 2, Content.Change(makeup)), GridBlock(2, 2, Content.Change(row("2"))),
            GridBlock(3, 3, Content.Change(row("3"))))
        assertEquals(listOf(0, 1, 0), TimetableSchedule.positioned(blocks).map { it.lane })
        val other = lesson(8, "架空科目B")
        val late = pdf.copy(lessons = listOf(lesson(7), lesson(8), other))
        val read = TimetableDaySchedule(late, null, null, emptyList(), false)
        val placed = TimetableSchedule.positioned(read.blocks(day, name, false))
        assertEquals(listOf(Triple(7, 8, 0), Triple(8, 8, 1)), placed.map { Triple(it.block.startPeriod, it.block.endPeriod, it.lane) })
        assertEquals(listOf(Content.Normal(lesson(7)), Content.Normal(other)), placed.map { it.block.content })
    }

    @Test
    fun termsAndClassPairsAreLimitedToTheirDeclaredScope() {
        val april = LocalDate.of(2032, 4, 1)
        val october = april.plusMonths(6)
        assertEquals(SchoolDateRange(april, october), TimetableSchedule.termRange(pdf))
        assertEquals(SchoolDateRange(october, april.plusYears(1)), TimetableSchedule.termRange(pdf.copy(term = "後期")))
        assertEquals(pdf.lessons, TimetableSchedule.lessons(day, name, pdf))
        assertTrue(TimetableSchedule.lessons(day, name, pdf.copy(term = null)).isEmpty())
        val rooms = setOf("1_1", "1_2", "1_3")
        val departments = setOf("1_CN", "1_ES", "1_IT")
        assertEquals(rooms, TimetableSchedule.firstYearHomerooms)
        assertEquals(departments, TimetableSchedule.firstYearDepartments)
        val options = TimetableSchedule.selectableClasses
        assertEquals(20, options.size)
        assertTrue(options.containsAll(listOf("1_ES", "5_IT", "AI_2")))
        assertFalse("AI_IT" in options)
        for (a in options + "1_ZZ") for (b in options + "1_ZZ") {
            assertEquals(a in rooms && b in departments || b in rooms && a in departments, TimetableSchedule.compatibleAdditionalClass(a, b))
        }
    }

    private val june = LocalDate.of(2026, 6, 4)
    private val pair = listOf("1_1", "1_IT")
    private val header = listOf("学 年", "学科・クラス", "月日", "時限", "変更内容", "変更前", "変更後", "教室")

    private fun shared(lessons: List<PDFLesson>, vararg rows: List<String>): TimetableDaySchedule {
        val resolution = ChangeNormalizer.resolve(listOf(header) + rows.toList(), 2026)
        val analysis = ChangeAnalysis("workbook", "架空.xlsx", 2026, Instant.EPOCH, resolution)
        return TimetableDaySchedule(pdf.copy(schoolYear = 2026, lessons = lessons), analysis, null, emptyList(), true)
    }

    @Test
    fun oneWorkbookRowAppliesOncePerLogicalLessonAcrossBothClasses() {
        val lessons = (1..2).flatMap { p ->
            pair.mapIndexed { index, cls -> PDFLesson(cls, 4, p, TimetableLessonNames(subject), subject, index + 1) }
        }
        for (kind in listOf("休講", "補講", "変更", "教室変更")) {
            val read = shared(lessons, listOf("1", "全", june.toString(), "1〜2", kind, subject, "架空科目B", "架空教室A"))
            for (selected in listOf(pair.take(1), pair.takeLast(1), pair)) {
                val plan = read.changePlan(june, selected, false)
                assertEquals(listOf(1, 2), plan.applications.map { it.period })
                assertEquals(List(2) { selected.toSet() }, plan.applications.map { it.memberships.keys })
                for (cls in selected) {
                    val card = plan.blocks(cls, false).single()
                    assertEquals(1 to 2, card.startPeriod to card.endPeriod)
                    val record = (card.content as Content.Change).change
                    assertEquals(kind, record.changeKind)
                    assertEquals(2, record.sourceRow)
                }
            }
        }
    }

    @Test
    fun separateRowsAndDifferentTeachersRetainDistinctApplications() {
        val same = pair.map { lesson(1).copy(className = it, weekday = 4) }
        val alternate = pair.mapIndexed { i, cls ->
            lesson(1, "架空科目B").copy(
                className = cls, weekday = 4, names = TimetableLessonNames("架空科目B", if (i == 0) "架空教員B" else "架空教員C", "架空教室A"),
            )
        }
        val cancel = listOf("1", "全", june.toString(), "1", "休講", subject, "")
        val parallel = shared(listOf(same[0], alternate[0], same[1], alternate[1]), cancel.take(5))
        val effects = parallel.changePlan(june, pair, false).applications
        assertEquals(listOf(pair.toSet(), setOf(pair.first()), setOf(pair.last())), effects.map { it.memberships.keys })
        assertEquals(listOf(1, 1, 1), effects.map { it.period })
        val explicit = listOf("1", "IT", june.toString(), "2", "補講", "", "架空科目C")
        val read = shared(alternate, cancel, cancel, explicit)
        val plan = read.changePlan(june, pair, false)
        assertEquals(listOf(1, 1, 2), plan.applications.map { it.period })
        assertEquals(listOf(3, 3), plan.applications.mapNotNull { it.memberships.values.first().sourceRow })
        assertEquals(setOf("1_IT"), plan.applications.last().memberships.keys)
        assertEquals(listOf(2, 3), ScheduleChange.sourceRowGroups(read.changes!!.records).mapNotNull { it.first().sourceRow })
        assertEquals(listOf(2, 3), read.sourceIndex.slot(june, 1, "1_IT", true).changes.map { it.sourceRow })
    }

    @Test
    fun allWeekdaysAndFirstYearPairsUseOnlyOneLaneForDisjointLessons() {
        val rooms = TimetableSchedule.firstYearHomerooms
        val options = TimetableSchedule.selectableClasses
        val pairs = rooms.flatMap { home -> TimetableSchedule.firstYearDepartments.flatMap { listOf(listOf(home, it), listOf(it, home)) } }
        val source = pdf.copy(lessons = (1..5).flatMap { weekday ->
            options.map { cls -> lesson(if (cls in rooms) 1 else 2).copy(weekday = weekday, className = cls) }
        })
        val index = TimetableSchedule.SourceIndex(source, null, null, emptyList())
        for (offset in 0L..4L) for (classes in options.map { listOf(it) } + pairs) {
            val date = day.plusDays(offset)
            val layout = TimetableSchedule.dayLayout(date, classes, source, null, false, null, emptyList(), false, sourceIndex = index)
            assertEquals(1, layout.laneCount)
            assertEquals(classes.size, layout.placements.size)
            assertEquals(classes.toSet(), layout.placements.flatMap { it.card.classNames }.toSet())
            assertTrue(layout.placements.all { it.startLane == 0.0 && it.laneSpan == 1.0 })
            assertEquals(classes.map { if (it in rooms) 1 else 2 }.sorted(), layout.placements.map { it.card.block.startPeriod }.sorted())
        }
    }

    @Test
    fun aNinthPeriodExtendsOnlyItsOwnDayWithoutInventingAClock() {
        val date = day.plusDays(1)
        val source = pdf.copy(lessons = listOf(lesson(1).copy(weekday = 2)))
        val change = makeup.copy(changeDate = date.toString(), period = "8,9")
        fun layout(data: ChangeAnalysis?) = TimetableSchedule.dayLayout(date, listOf(name), source, data, true, null, emptyList(), false)
        val late = layout(changes(listOf(change)))
        assertEquals(9, late.periodCount)
        assertEquals(listOf(1 to 1, 8 to 9), late.placements.map { it.card.block.startPeriod to it.card.block.endPeriod })
        assertEquals((2..7).toList(), late.emptyPeriods)
        val plain = layout(null)
        assertEquals(8, plain.periodCount)
        assertEquals((2..9).toList(), plain.emptyPeriods(9))
        for ((last, count) in listOf(3 to 8, 10 to 10, 40 to 12)) assertEquals(1..count, TimetablePeriods.shown(listOf(last)))
        assertEquals("15:15〜16:00", TimetableSchedule.normalPeriodTime(8))
        assertNull(TimetableSchedule.normalPeriodTime(9))
    }

    @Test
    fun weekBoundsIncludeThePartialOpeningAndClosingWeeks() {
        val october = LocalDate.of(2032, 10, 4)
        assertFalse(TimetableSchedule.isSameAcademicHalf(october.minusWeeks(1), october))
        assertTrue(TimetableSchedule.isSameAcademicHalf(october, october.plusWeeks(1)))
        val records = changes(listOf(row("1").copy(changeDate = october.toString())))
        assertFalse(TimetableSchedule.hasWeekData(october, listOf(name), pdf, null, null, false))
        assertTrue(TimetableSchedule.hasWeekData(october, listOf(name), pdf, records, null, true))
        for (monday in listOf(LocalDate.of(2026, 10, 5), LocalDate.of(2027, 4, 5))) {
            assertTrue(TimetableSchedule.weekOverlapsAcademicHalf(monday.minusWeeks(1), monday))
            assertFalse(TimetableSchedule.weekOverlapsAcademicHalf(monday.minusWeeks(2), monday))
        }
        val start = LocalDate.of(2026, 10, 1)
        val bounds = TimetableSchedule.reachableWeekBounds(start, listOf(name), null, null, null, false)
        assertEquals(LocalDate.of(2026, 9, 28)..LocalDate.of(2027, 3, 29), bounds)
        assertTrue(start.plusDays(11) in bounds)
        assertFalse(start.minusDays(10) in bounds)
    }

    private fun event(date: LocalDate, tag: String, kind: EventType?, title: String = "架空行事A") =
        PDFSchoolEvent(date.toString(), "全クラス", title, 0, apiTag = tag, classification = kind?.let { PDFEventClassification(it) })

    private fun calendar(vararg events: PDFSchoolEvent) =
        pdf.copy(kind = MaterialKind.events, term = null, lessons = emptyList(), events = events.toList())

    @Test
    fun onlyWeekendEventsAndMakeupDaysAddColumnsWithoutLessons() {
        val week = (0L..6L).map { day.plusDays(it) }
        val weekend = week.takeLast(2)
        for ((tag, kind) in listOf("行事（授業なし）" to EventType.schoolEventNoClass, "補講日" to EventType.supplementary,
            "授業なし" to null, "行事メモ" to null)) {
            val events = calendar(*weekend.map { event(it, tag, kind) }.toTypedArray())
            assertEquals(if (kind == null) week.take(5) else week,
                TimetableSchedule.displayedDays(day, listOf(name), null, null, events, true, false))
            if (kind != null) for (date in weekend) {
                val plan = TimetableSchedule.dayPlan(date, events)
                assertEquals("架空行事A", TimetableSchedule.fullDayEventTitle(plan, false))
                val change = makeup.copy(changeDate = date.toString())
                val cards = schedule(listOf(change), events).blocks(date, name, false)
                assertEquals(Content.Change(change), cards.single().content)
                assertNull(TimetableSchedule.fullDayEventTitle(plan, listOf(TimetableSchedule.positioned(cards))))
            }
        }
    }

    @Test
    fun closedDaysKeepChangesAndPreparedIndexesDoNotShareCalendarState() {
        val a = event(day, "授業なし", EventType.noClass, "架空休業A")
        val b = event(day, "行事（授業なし）", EventType.schoolEventNoClass, "架空休業B")
        val closed = calendar(a, b)
        val plan = TimetableSchedule.dayPlan(day, closed)
        assertEquals("架空休業A・架空休業B", TimetableSchedule.fullDayEventTitle(plan, false))
        assertNull(TimetableSchedule.fullDayEventTitle(plan, true))
        val exam = calendar(event(day, "テスト", EventType.special))
        assertTrue(TimetableSchedule.dayPlan(day, exam).apiTest)
        val change = row("1")
        val data = changes(listOf(change))
        val materials = TimetableSchedule.SourceIndex.Materials(pdf, data)
        val override = a.copy(apiTag = null, classification = PDFEventClassification(EventType.weekdayOverride, 2))
        val reviewed = override.copy(classification = PDFEventClassification(EventType.weekdayOverride, 2, needsReview = true))
        for (events in listOf(closed, exam, calendar(override), calendar(reviewed), null)) {
            val prepared = TimetableSchedule.SourceIndex(materials, events, emptyList())
            val fresh = TimetableSchedule.SourceIndex(pdf, data, events, emptyList())
            for (period in 1..12) for (enabled in listOf(false, true)) {
                val slot = prepared.slot(day, period, name, enabled)
                assertEquals(fresh.slot(day, period, name, enabled), slot)
                val expected = if (events == null || events.events == listOf(reviewed)) pdf.lessons.filter { it.period == period } else emptyList()
                assertEquals(expected, slot.baseLessons)
                assertTrue(slot.specialLessons.isEmpty())
                assertEquals(if (enabled && period == 1) listOf(change) else emptyList(), slot.changes)
                assertEquals(if (slot.changes.isEmpty()) expected else emptyList(), slot.displayedLessons)
            }
        }
        assertEquals(listOf(a, b), closed.events)
    }

    @Test
    fun staggeredInternationalLessonsStayToTheRightOfOrdinaryCards() {
        val spans = listOf(subject to 1..4, "架空科目B" to 3..4, "留学生向け架空科目C" to 1..2, "留学生向け架空科目D" to 2..3)
        val source = pdf.copy(lessons = spans.flatMap { (title, range) -> range.map { lesson(it, title) } })
        for (show in listOf(true, false)) {
            val layout = TimetableSchedule.dayLayout(day, listOf(name), source, null, false, null, emptyList(), show)
            assertEquals(if (show) 3 else 2, layout.laneCount)
            assertEquals((5..8).toList(), layout.emptyPeriods)
            val expected = if (show) spans else spans.take(2)
            assertEquals(expected.size, layout.placements.size)
            for ((title, range) in expected) {
                val placed = layout.placements.single { it.card.block.content == Content.Normal(lesson(range.first, title)) }
                assertEquals(range, placed.card.block.startPeriod..placed.card.block.endPeriod)
                if (placed.card.isInternational) continue
                for (other in layout.placements.filter { it.card.isInternational }) {
                    if (other.card.block.endPeriod >= range.first && other.card.block.startPeriod <= range.last) {
                        assertTrue(placed.startLane + placed.laneSpan <= other.startLane)
                    }
                }
            }
        }
    }

    @Test
    fun equalWidthsUseTheEntireClearSpanOfBothCards() {
        val rows = listOf(1 to "A", 1 to "B", 1 to "C", 3 to "D", 3 to "E", 4 to "D")
        val source = pdf.copy(lessons = rows.map { (p, id) -> lesson(p, "架空科目$id") })
        val layout = TimetableSchedule.dayLayout(day, listOf(name), source, null, false, null, emptyList(), false)
        assertEquals(3, layout.laneCount)
        assertEquals(5, layout.placements.size)
        assertEquals(listOf(2, 5, 6, 7, 8), layout.emptyPeriods)
        val later = layout.placements.filter { it.card.block.startPeriod == 3 }
        assertEquals(listOf(0.0, 1.5), later.map { it.startLane })
        assertEquals(listOf(1.5, 1.5), later.map { it.laneSpan })
        assertEquals(listOf(4, 3), later.map { it.card.block.endPeriod })
    }

    @Test
    fun sharedLessonsRequireOneUnambiguousPrintedOrigin() {
        val selected = listOf("1_2", "1_ES")
        val first = lesson(1).copy(className = selected.first())
        val second = first.copy(className = selected.last())
        val moved = second.copy(sourceClassName = first.className)
        fun read(vararg items: PDFLesson) = TimetableSchedule.dayLayout(
            day, selected, pdf.copy(lessons = items.toList()), null, true, null, emptyList(), false,
        )
        assertEquals(2, read(first, second).laneCount)
        val shared = read(first, moved)
        assertEquals(1, shared.laneCount)
        val card = shared.placements.single().card
        assertEquals(selected, card.classNames)
        assertEquals(listOf(Content.Normal(first), Content.Normal(moved)), card.blocks.map { it.content })
        val duplicate = read(first, first, moved)
        assertEquals(3, duplicate.laneCount)
        assertEquals(3, duplicate.placements.size)
    }

    @Test
    fun confirmedDepartmentUpdatesSupersedeOnlyTheMatchingRetainedLesson() {
        val date = LocalDate.of(2032, 6, 4)
        fun resolve(id: String, vararg rows: List<String>): ChangeAnalysis {
            val data = ChangeNormalizer.resolve(listOf(header.dropLast(1)) + rows.toList(), 2032)
            return ChangeAnalysis(id, "架空.xlsx", 2032, Instant.EPOCH, data)
        }
        val old = resolve("old", listOf("1", "1", date.toString(), "1", "休講", subject, ""),
            listOf("1", "2", date.toString(), "1", "休講", subject, ""))
        val data = resolve("current", listOf("1", "全", date.toString(), "1", "変更", "", "架空科目B"),
            listOf("1", "IT", date.toString(), "1", "変更", subject, "架空科目C")).retainLastKnown(old)
        val home = lesson(1).copy(className = pair.first(), weekday = 5)
        val other = home.copy(names = home.names.copy(teacher = "架空教員B"))
        val both = listOf(home, home.copy(className = pair.last()), home.copy(className = "1_2"))
        fun agenda(items: List<PDFLesson>) = TimetableDaySchedule(pdf.copy(lessons = items), data, null, emptyList(), true)
        val single = agenda(both)
        val plan = single.changePlan(date, pair, false)
        val confirmed = plan.applications.single().memberships.getValue(pair.last())
        assertEquals(setOf(pair.last()), plan.applications.single().memberships.keys)
        assertEquals("架空科目C", confirmed.afterSubject)
        assertEquals(listOf(pair.first()), single.relatedChanges(confirmed, date, pair).map { it.displayClassName })
        assertTrue(single.relatedChanges(confirmed, date, pair.takeLast(1)).isEmpty())
        assertTrue(plan.blocks(pair.first(), false).isEmpty())
        assertEquals(Content.Change(confirmed), plan.blocks(pair.last(), false).single().content)
        assertEquals("old", single.sourceIndex.slot(date, 1, pair.first(), true).changes.single().retainedFrom?.sourceDigest)
        val parallel = agenda(both + other).changePlan(date, pair, false)
        assertEquals(2, parallel.applications.size)
        val retained = parallel.applications.single { it.memberships[pair.first()]?.retainedFrom != null }
        assertEquals(TimetableSchedule.DayChangePlan.Lesson.Normal(subject, "架空教員B", "架空教室A"), retained.affectedLesson)
        assertEquals(Content.Change(retained.memberships.getValue(pair.first())), parallel.blocks(pair.first(), false).single().content)
    }

    @Test
    fun pendingPeriodsKeepOldAndNewEditionsSeparate() {
        val scope = ChangeUnresolvedTargets.Scope(2032, listOf("1"), ChangeUnresolvedTargets.Scope.Reason.undefinedSchoolYear)
        val targets = listOf("1,2", "架空時限未確認").mapIndexed { i, period ->
            ChangeUnresolvedTargets(8 + i, day.plusDays(i.toLong()).toString(), period, scope, emptyList(), null, "架空", "架空")
        }
        val home = makeup.copy(className = pair.first(), canonicalText = pair.first(), sourceRow = 7,
            teacher = "架空教員A", rawText = "架空の共通補講", explicitTargets = pair)
        val previous = home.copy(className = pair.last(), canonicalText = pair.last())
        val retained = RetainedChangeEdition("old", "架空.xlsx", ChangeAnalysis.parserVersion, 2032, Instant.EPOCH, records = listOf(previous))
        val data = changes(listOf(home)).copy(defaultYear = 2032, unresolvedTargets = targets, retainedEditions = listOf(retained))
        fun layout(source: ChangeAnalysis) = TimetableSchedule.dayLayout(day, pair, null, source, true, null, emptyList(), false)
        val first = layout(data)
        assertEquals(2, first.laneCount)
        assertEquals(pair.map { listOf(it) }, first.placements.map { it.card.classNames })
        val latest = previous.copy(period = "1", note = "変更", afterSubject = "架空最新科目C")
        val changed = data.copy(records = listOf(home, latest))
        val cards = layout(changed).placements.filter { it.card.classNames == pair.takeLast(1) }.map { it.card.block }
        assertEquals(listOf(1, 2), cards.map { it.startPeriod })
        assertEquals(Content.Change(latest), cards.first().content)
        assertEquals("old", (cards.last().content as Content.Change).change.retainedFrom?.sourceDigest)
        for (enabled in listOf(true, false)) {
            val read = TimetableDaySchedule(null, changed, null, emptyList(), enabled)
            assertEquals(if (enabled) setOf(1, 2) else emptySet(), read.pendingChangePeriods(day, pair))
            assertTrue(read.pendingChangePeriods(day, listOf("2_IT")).isEmpty())
            assertEquals(if (enabled) (1..8).toSet() else emptySet(), read.pendingChangePeriods(day.plusDays(1), pair))
        }
    }

    private fun table(kind: SpecialScheduleKind, cls: String, clock: String, vararg items: Pair<IntRange, String>) =
        SpecialScheduleAnalysis(
            kind = kind, sourceDigest = kind.name, sourceName = "架空.pdf", parsedAt = Instant.EPOCH, schoolYear = 2032,
            coveredDates = listOf(day.toString()), coveredClasses = listOf(cls),
            periodTimes = items.flatMap { it.first }.associateWith { clock }, dedicatedTimeDate = day.toString(),
            lessons = items.flatMap { (range, title) -> range.map { p ->
                SpecialScheduleLesson(day.toString(), cls, p, range.first, range.last, clock, listOf(title), 1)
            } },
        )

    @Test
    fun changesHideBothSpecialOriginalsAndBlanksStayEmpty() {
        val clock = "08:50〜09:35"
        val tables = listOf(table(SpecialScheduleKind.exam, name, clock, 1..1 to "架空科目B"),
            table(SpecialScheduleKind.examReturn, name, clock, 1..1 to "架空科目C"))
        val change = row("1", after = "架空科目D").copy(beforeSubject = "架空科目B")
        val index = schedule(listOf(change), special = tables).sourceIndex
        val base = index.slot(day, 1, name, false)
        assertTrue(base.displayedLessons.isEmpty())
        assertEquals(tables.flatMap { it.lessons }, base.displayedSpecialLessons.map { it.lesson })
        assertEquals(listOf(clock, clock), base.specialLessons.map { it.timeRange })
        val replaced = index.slot(day, 1, name, true)
        assertTrue(replaced.displayedSpecialLessons.isEmpty())
        assertEquals(base.specialLessons, replaced.specialLessons)
        assertEquals(listOf(change), replaced.changes)
        for (p in 2..8) assertEquals(TimetableSchedule.Slot(emptyList(), emptyList(), emptyList()), index.slot(day, p, name, true))
    }

    @Test
    fun parallelExamsAndReturnsUseTheirOwnClocks() {
        val cls = "4_IT"
        val normal = pdf.copy(lessons = (1..8).map { lesson(it).copy(className = cls) })
        val tables = listOf(
            table(SpecialScheduleKind.exam, cls, "09:00〜09:45", 1..3 to "架空試験A", 2..2 to "架空試験B", 2..2 to "留学生向け架空試験C"),
            table(SpecialScheduleKind.examReturn, cls, "12:50〜13:35", 5..5 to "架空返却D"),
        )
        val layout = TimetableSchedule.dayLayout(day, listOf(cls), normal, null, false, null, tables, true)
        assertEquals(3, layout.laneCount)
        assertEquals(listOf(4, 6, 7, 8), layout.emptyPeriods)
        assertEquals(4, layout.placements.size)
        val exams = layout.placements.filter { it.card.block.startPeriod <= 2 }.sortedBy { it.startLane }
        assertEquals(listOf(1.0, 1.0, 1.0), exams.map { it.laneSpan })
        assertEquals(listOf(3, 1, 1), exams.map { it.card.block.span })
        assertTrue(exams.last().card.isInternational)
        val returned = layout.placements.single { it.card.block.startPeriod == 5 }
        assertEquals(0.0..<3.0, returned.horizontalRange)
        val item = (returned.card.block.content as Content.Special).item
        assertEquals(SpecialScheduleKind.examReturn, item.kind)
        assertEquals("12:50〜13:35", item.timeRange)
    }

    @Test
    fun mergedPeriodsPreserveAllPrintedTextAndSplitOnDifferentNames() {
        for (last in listOf(subject, "$subject 架空の注記")) {
            val originals = listOf(lesson(2), lesson(3), lesson(4).copy(sourceText = last))
            val normal = pdf.copy(lessons = originals + lesson(5, "架空科目B"))
            val cards = TimetableDaySchedule(normal, null, null, emptyList(), false).blocks(day, name, false)
            assertEquals(listOf(2 to 4, 5 to 5), cards.map { it.startPeriod to it.endPeriod })
            assertEquals(originals.map { Content.Normal(it) }, listOf(cards.first().content) + cards.first().continuation)
        }
        val clock = "09:00〜09:45"
        val exam = table(SpecialScheduleKind.exam, name, clock, 1..1 to subject, 2..2 to subject)
        val card = schedule(emptyList(), special = listOf(exam)).blocks(day, name, false).single()
        assertEquals(1 to 2, card.startPeriod to card.endPeriod)
        assertEquals(exam.lessons, (listOf(card.content) + card.continuation).map { (it as Content.Special).item.lesson })
    }

    @Test
    fun visibleRectanglesDetermineTheNumberOfLanes() {
        val items = listOf(1..2, 2..3, 3..4, 3..3, 5..5, 6..6).flatMapIndexed { i, periods ->
            val title = (if (i == 1 || i == 5) "留学生向け" else "") + "架空科目" + ('A' + i)
            periods.map { lesson(it, title).copy(className = pair[i % 2]) }
        }
        fun layout(show: Boolean, rows: List<PDFLesson> = items) = TimetableSchedule.dayLayout(
            day, pair, pdf.copy(lessons = rows), null, false, null, emptyList(), show,
        )
        val visible = layout(true)
        assertEquals(visible, layout(true))
        assertEquals(3, visible.laneCount)
        assertEquals(listOf(7, 8), visible.emptyPeriods)
        assertEquals(6, visible.placements.size)
        val cards = visible.placements.associateBy { (it.card.block.content as Content.Normal).lesson.names.subject.last() }
        assertEquals(listOf(1..2, 2..3, 3..4, 3..3, 5..5, 6..6), ('A'..'F').map {
            val block = cards.getValue(it).card.block
            block.startPeriod..block.endPeriod
        })
        for (id in "ACD") assertTrue(cards.getValue(id).lane < cards.getValue('B').lane)
        for (id in "EF") assertEquals(3.0, cards.getValue(id).laneSpan)
        for (a in visible.placements) for (b in visible.placements) {
            if (a.lane < b.lane && a.card.block.overlaps(b.card.block)) assertTrue(a.startLane + a.laneSpan <= b.startLane)
        }
        val hidden = layout(false)
        assertEquals(2, hidden.laneCount)
        assertEquals(4, hidden.placements.size)
        assertEquals(listOf(6, 7, 8), hidden.emptyPeriods)
        assertEquals(2.0, hidden.placements.single { it.card.block.startPeriod == 1 }.laneSpan)
        val narrow = layout(false, items.filterNot { it.names.subject.endsWith("D") })
        assertEquals(1, narrow.laneCount)
        assertEquals(3, narrow.placements.size)
        assertTrue(narrow.placements.all { it.lane == 0 && it.laneSpan == 1.0 })
    }

    @Test
    fun internationalChangesStayRightInBothSelectionOrders() {
        val both = listOf("1_2", "1_ES")
        val titles = listOf(subject, "留学生向け架空科目B", "架空科目C", "架空科目D", "架空科目E", "留学生向け架空科目F")
        val items = listOf(1..2, 2..3, 5..6, 5..6, 7..8, 7..8).flatMapIndexed { i, periods ->
            periods.map { lesson(it, titles[i]).copy(className = both[i % 2]) }
        }
        fun change(i: Int, cls: String, periods: String, before: String, after: String) =
            row(periods, "変更", after).copy(className = cls, beforeSubject = before, rawText = "架空の変更$i",
                canonicalText = cls, sourceRow = i, explicitTargets = if (i == 11) both else listOf(cls))
        val data = changes(listOf(change(10, both.first(), "1,2", titles[0], "架空変更A"),
            change(11, both.first(), "5,6", titles[2], "架空共通変更"), change(11, both.last(), "5,6", titles[2], "架空共通変更"),
            change(12, both.last(), "7,8", titles[5], "留学生向け架空変更F")))
        for (classes in listOf(both, both.reversed())) for (show in listOf(false, true)) {
            val layout = TimetableSchedule.dayLayout(day, classes, pdf.copy(lessons = items), data, true, null, emptyList(), show)
            val cards = layout.placements.associateBy {
                when (val content = it.card.block.content) {
                    is Content.Normal -> content.lesson.names.subject
                    is Content.Change -> content.change.afterSubject
                    else -> error("Unexpected special lesson")
                }
            }
            assertEquals(cards.size, layout.placements.size)
            val right = listOf(titles[1], "留学生向け架空変更F")
            val left = listOf("架空変更A", titles[4])
            assertEquals((left + "架空共通変更" + if (show) right else emptyList()).toSet(), cards.keys)
            assertEquals(if (show) 2 else 1, layout.laneCount)
            assertEquals(if (show) listOf(4) else listOf(3, 4), layout.emptyPeriods)
            for (title in left) assertEquals(0.0..<1.0, cards.getValue(title).horizontalRange)
            if (show) for (title in right) assertEquals(1.0..<2.0, cards.getValue(title).horizontalRange)
            val common = cards.getValue("架空共通変更")
            assertEquals(0.0..<layout.laneCount.toDouble(), common.horizontalRange)
            assertEquals(classes, common.card.classNames)
            assertEquals(5 to 6, common.card.block.startPeriod to common.card.block.endPeriod)
        }
    }
}
