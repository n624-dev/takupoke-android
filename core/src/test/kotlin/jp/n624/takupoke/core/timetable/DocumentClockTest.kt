package jp.n624.takupoke.core.timetable

import java.time.Instant
import java.time.LocalDate
import jp.n624.takupoke.core.changes.ChangeAnalysis
import jp.n624.takupoke.core.changes.ScheduleChange
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.pdf.PDFAnalysis
import jp.n624.takupoke.core.pdf.PDFLesson
import jp.n624.takupoke.core.pdf.PDFSchoolEvent
import jp.n624.takupoke.core.special.SpecialScheduleAnalysis
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.special.SpecialScheduleKind.exam
import jp.n624.takupoke.core.special.SpecialScheduleKind.examReturn
import jp.n624.takupoke.core.special.SpecialScheduleLesson
import jp.n624.takupoke.core.special.TimetableLessonNames
import jp.n624.takupoke.core.times.TimetableTimes
import jp.n624.takupoke.core.timetable.TimetableSchedule.GridBlock
import jp.n624.takupoke.core.timetable.TimetableSchedule.GridBlock.Content
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DocumentClockTest {
    private val day = LocalDate.of(2032, 4, 5)
    private val name = "1_ZZ"
    private val clocks = mapOf(1 to "08:50〜09:35", 2 to "09:50〜10:35")
    private val merged = "08:50〜10:20"
    private val fields = listOf("架空科目A", "架空教員A", "架空教室A")

    private fun source(kind: SpecialScheduleKind, recorded: String? = merged) = SpecialScheduleAnalysis(
        kind = kind, sourceDigest = kind.name, sourceName = "架空.pdf", parsedAt = Instant.EPOCH, schoolYear = 2032,
        coveredDates = listOf(day.toString()), coveredClasses = listOf(name), periodTimes = clocks,
        lessons = (1..2).map { SpecialScheduleLesson(day.toString(), name, it, 1, 2, recorded, fields, 1) },
        dedicatedTimeDate = day.toString().takeIf { kind == examReturn },
    )

    private fun row(period: String, teacherOnly: Boolean = false) = ScheduleChange(
        day.toString(), name, period, fields[0], if (teacherOnly) fields[0] else "架空科目B",
        "架空教員B", fields[2], "変更", "架空原文", "架空正規化",
    )

    private fun analysis(rows: List<ScheduleChange>) = ChangeAnalysis(
        sourceDigest = "test", sourceName = "架空.xlsx", defaultYear = 2032, parsedAt = Instant.EPOCH, records = rows,
    )
    private fun normal(lessons: List<PDFLesson>) = PDFAnalysis(
        kind = MaterialKind.timetable, sourceDigest = "test", sourceName = "架空.pdf", parsedAt = Instant.EPOCH,
        schoolYear = 2032, term = "前期", lessons = lessons, events = emptyList(), notices = emptyList(),
    )

    private fun schedule(
        sources: List<SpecialScheduleAnalysis>, change: ScheduleChange? = null, events: PDFAnalysis? = null,
    ) = TimetableDaySchedule(null, change?.let { analysis(listOf(it)) }, events, sources, true)

    private fun TimetableDaySchedule.cards() = blocks(day, name, false)
    private fun TimetableDaySchedule.common(period: Int, international: Boolean = false) =
        commonPeriodTime(period, listOf(day), listOf(name), international)

    private fun TimetableDaySchedule.active(card: GridBlock, time: String) =
        isInProgress(card, day, name, Instant.parse("${day}T$time:00+09:00"))

    private fun TimetableDaySchedule.checkChange(change: ScheduleChange, expected: String?): GridBlock {
        val card = cards().single { it.content is Content.Change }
        assertEquals(expected, cardTime(card, day, name))
        assertEquals(listOf(expected), changeTimeRanges(change))
        return card
    }

    @Test
    fun wholeReplacementKeepsThePrintedClockIncludingTeacherOnlyChanges() {
        for (kind in SpecialScheduleKind.entries) for (teacherOnly in listOf(false, true)) {
            val change = row("1,2", teacherOnly)
            val read = schedule(listOf(source(kind)), change)
            val block = read.checkChange(change, merged)
            assertEquals(block, read.cards().single())
            assertEquals(1..2, block.startPeriod..block.endPeriod)
            for (clock in listOf("08:49", "08:50", "09:40", "10:19", "10:20", "10:25")) {
                assertEquals(clock >= "08:50" && clock < "10:20", read.active(block, clock), clock)
            }
            assertEquals(clocks[2], read.common(2))
        }
    }

    @Test
    fun partialAndUnrecordedReplacementsUseIndividualClocks() {
        for (kind in SpecialScheduleKind.entries) {
            for ((period, expected) in clocks) {
                val change = row(period.toString())
                val read = schedule(listOf(source(kind)), change)
                val block = read.checkChange(change, expected)
                assertEquals(period..period, block.startPeriod..block.endPeriod)
                assertEquals(listOf(1, 2), read.cards().map { it.startPeriod }.sorted())
            }
            val change = row("1,2")
            val read = schedule(listOf(source(kind, null)), change)
            val block = read.checkChange(change, "08:50〜10:35")
            assertTrue(read.active(block, "10:25"))
            assertFalse(read.active(block, "09:40"))
        }
    }

    @Test
    fun allApplicableDocumentsMustAgreeOnTheFullRange() {
        val change = row("1,2")
        for (other in listOf(source(examReturn), source(examReturn, "08:50〜10:30"), source(examReturn, null).copy(periodTimes = emptyMap()))) {
            val read = schedule(listOf(source(exam), other), change)
            val agreed = other.lessons.first().timeRange == merged
            val card = read.checkChange(change, merged.takeIf { agreed })
            assertEquals(agreed, read.active(card, "09:00"))
        }
    }

    @Test
    fun anEmptyPeriodStillContributesItsDocumentClock() {
        val change = row("1")
        for (kind in SpecialScheduleKind.entries) {
            val other = source(if (kind == exam) examReturn else exam)
            for (clock in listOf(clocks[1], "09:00〜09:35", null)) {
                val empty = other.copy(
                    periodTimes = if (clock == null) emptyMap() else mapOf(1 to clock),
                    lessons = listOf(other.lessons.last().copy(spanStart = 2, timeRange = null, lines = listOf("架空科目C"))),
                )
                for (sources in listOf(listOf(empty, source(kind)), listOf(source(kind), empty))) {
                    val read = schedule(sources, change)
                    val expected = clock.takeIf { it == clocks[1] }
                    read.checkChange(change, expected)
                    assertEquals(expected, read.common(1))
                }
            }
        }
    }

    @Test
    fun aRequiredButMissingDocumentMakesOnlyTheChangeClockUnknown() {
        val events = normal(emptyList()).copy(kind = MaterialKind.events, term = null, events = listOf("テスト", "テスト返却").map {
            PDFSchoolEvent(day.toString(), "全クラス", "架空行事", 0, endDate = day.toString(), apiTag = it)
        })
        val change = row("1")
        for (sources in listOf(listOf(source(exam)), listOf(source(examReturn)), listOf(source(exam), source(examReturn)))) {
            val read = schedule(sources, change, events)
            val expected = clocks[1].takeIf { sources.size == 2 }
            val card = read.checkChange(change, expected)
            assertEquals(expected, read.common(1))
            assertEquals(sources.size == 2, read.active(card, "09:00"))
            if (sources.size == 1) {
                val own = schedule(sources, events = events)
                assertEquals(merged, own.cardTime(own.cards().single(), day, name))
            }
        }
    }

    @Test
    fun hiddenLessonsDoNotSuppressTheVisibleClock() {
        fun one(kind: SpecialScheduleKind, subject: String, time: String) = source(kind).copy(
            periodTimes = mapOf(1 to time),
            lessons = listOf(SpecialScheduleLesson(day.toString(), name, 1, 1, 1, time, listOf(subject), 1)),
        )
        val hidden = one(exam, "留 架空試験科目A", "09:00〜09:40")
        val shown = one(examReturn, "架空返却科目B", "10:00〜10:20")
        for (sources in listOf(listOf(hidden, shown), listOf(shown, hidden))) {
            val read = schedule(sources)
            assertEquals(1, read.cards().size)
            assertEquals("10:00〜10:20", read.common(1))
            assertNull(read.common(1, true))
        }
    }

    @Test
    fun visuallyMergedIndependentSpecialCellsKeepTheirBreak() {
        val times = mapOf(1 to "09:00〜09:20", 2 to "09:30〜09:50")
        for (kind in SpecialScheduleKind.entries) {
            val joined = source(kind, "09:00〜09:50")
            val separate = joined.copy(periodTimes = times, lessons = joined.lessons.map {
                it.copy(spanStart = it.period, spanEnd = it.period, timeRange = times[it.period])
            })
            for (document in listOf(joined, separate)) {
                val read = schedule(listOf(document))
                val card = read.cards().single()
                assertEquals(1..2, card.startPeriod..card.endPeriod)
                assertTrue(read.active(card, "09:00"))
                assertEquals(document == joined, read.active(card, "09:25"))
                assertFalse(read.active(card, "09:50"))
            }
        }
    }

    @Test
    fun normalAndChangedCardsRespectBreaksAndLunchUnderBothClocks() {
        val shifted = listOf("08:55", "09:40", "10:35", "11:20", "12:55", "13:40", "14:35", "15:20")
        val periods = shifted.mapIndexed { index, start ->
            TimetableTimes.Period(index + 1, start, java.time.LocalTime.parse(start).plusMinutes(45).toString())
        }
        val custom = TimetableTimes(1, listOf(TimetableTimes.Day(day.toString(), periods))).validated()
        for (times in listOf(null, custom)) {
            fun clock(p: Int) = times?.time(day, p) ?: TimetableSchedule.normalPeriodTimes[p - 1]
            for ((p, gap) in listOf(1 to "09:35", 2 to "10:25", 4 to "12:25")) {
                val start = clock(p).substringBefore('〜')
                val end = clock(p + 1).substringAfter('〜')
                for (same in listOf(true, false)) {
                    val pdf = normal((p..p + 1).map {
                        val subject = if (same || it == p) "架空科目A" else "架空科目B"
                        PDFLesson(name, 1, it, TimetableLessonNames(subject), "架空原文", 1)
                    })
                    val read = TimetableDaySchedule(pdf, null, null, emptyList(), true, times)
                    val cards = read.cards()
                    assertEquals(if (same) 1 else 2, cards.size)
                    assertEquals(listOf(p, p + 1), cards.flatMap { (it.startPeriod..it.endPeriod).toList() })
                    assertEquals(p == 1, cards.any { read.active(it, gap) })
                    assertTrue(read.active(cards.first(), start))
                    assertFalse(cards.any { read.active(it, end) })
                }
                for (kind in listOf("変更", "補講")) {
                    val change = row("$p,${p + 1}").copy(changeKind = kind, note = "架空備考", teacher = "", room = "")
                    val read = TimetableDaySchedule(null, analysis(listOf(change)), null, emptyList(), true, times)
                    val card = read.cards().single()
                    assertEquals("$start〜$end", read.cardTime(card, day, name))
                    assertEquals(p == 1, read.active(card, gap))
                    assertTrue(read.active(card, start))
                    assertFalse(read.active(card, end))
                }
            }
        }
    }

    @Test
    fun disjointChangesAgreeInDetailsGridAndIndex() {
        val cls = "2_IT"
        val classes = listOf(cls)
        fun change(period: String) = row(period).copy(className = cls, beforeSubject = "", teacher = "", room = "", note = "")
        val target = change("1,3")
        val overlaps = listOf(change("3"), change("3,5"))
        val rows = listOf(target) + overlaps + listOf(change("2"), change("1").copy(className = "1_CN"), change("1").copy(changeDate = "2032-04-06"))
        val pdf = normal((1..3).map { PDFLesson(cls, 1, it, TimetableLessonNames("架空科目$it"), "", 1) })
        val schedule = TimetableDaySchedule(pdf, analysis(rows), null, emptyList(), true)
        val presentation = TimetablePresentation(schedule, null)
        val selection = presentation.changeSelection(target, classes)
        assertEquals(listOf(1, 3), selection.baseLessons.map { it.period })
        assertEquals(listOf("架空科目1", "架空科目3"), selection.comparison.groups.map { it.pairs.first().before })
        assertEquals(listOf(listOf(1), listOf(3)), selection.comparison.groups.map { it.periods })
        assertEquals(overlaps, selection.relatedChanges)
        val explicit = target.copy(beforeSubject = "架空明記科目A")
        assertEquals(explicit.beforeSubject, presentation.comparison(explicit).groups.first().pairs.first().before)
        for (notation in listOf("1,3", "3,1", "1・3限", "確認が必要")) {
            val item = change(notation)
            val changes = analysis(listOf(item))
            val read = TimetableDaySchedule(pdf, changes, null, emptyList(), true)
            val affected = if (notation == "確認が必要") emptyList() else listOf(1, 3)
            val cards = read.blocks(day, cls, false)
            assertEquals(listOf(1, 2, 3), cards.map { it.startPeriod })
            assertEquals(listOf(1, 2, 3), cards.map { it.endPeriod })
            assertEquals(affected, cards.filter { it.content is Content.Change }.map { it.startPeriod })
            for (p in 1..3) {
                val slot = TimetableSchedule.slot(day, p, cls, pdf, changes, true)
                assertEquals(if (p in affected) listOf(item) else emptyList(), slot.changes)
                assertEquals(slot, read.sourceIndex.slot(day, p, cls, true))
                if (p !in affected) assertEquals("架空科目$p", (cards[p - 1].content as Content.Normal).lesson.names.subject)
            }
        }
        for (kind in SpecialScheduleKind.entries) {
            val special = source(kind).copy(
                coveredClasses = classes, periodTimes = mapOf(1 to "09:00〜09:20", 3 to "10:00〜10:20"),
                lessons = listOf(1, 3).map { SpecialScheduleLesson(day.toString(), cls, it, it, it, null, listOf("架空試験科目$it"), 1) },
            )
            val read = TimetableDaySchedule(pdf, analysis(rows), null, listOf(special), true)
            val detail = TimetablePresentation(read, null).changeSelection(target, classes)
            assertTrue(detail.baseLessons.isEmpty())
            assertEquals(listOf(1, 3), detail.baseSpecialLessons.map { it.lesson.period })
            assertEquals(listOf(kind.title, kind.title), detail.comparison.groups.map { it.pairs.first().source?.title })
        }
        assertTrue(presentation.changeSelection(change("invalid"), classes).baseLessons.isEmpty())
        assertTrue(presentation.changeSelection(change("1").copy(changeDate = "invalid"), classes).relatedChanges.isEmpty())
    }
}
