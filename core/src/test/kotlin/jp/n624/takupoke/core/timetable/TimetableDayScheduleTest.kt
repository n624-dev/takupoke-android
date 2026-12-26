package jp.n624.takupoke.core.timetable

import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import jp.n624.takupoke.core.changes.ChangeAnalysis
import jp.n624.takupoke.core.changes.ScheduleChange
import jp.n624.takupoke.core.common.displayWeekStart
import jp.n624.takupoke.core.common.iso8601
import jp.n624.takupoke.core.common.monday
import jp.n624.takupoke.core.home.HomeSchedule
import jp.n624.takupoke.core.l10n.AppLanguage
import jp.n624.takupoke.core.l10n.L10n
import jp.n624.takupoke.core.materials.AcquisitionAttempt
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.materials.MaterialLibraryState
import jp.n624.takupoke.core.materials.MaterialRecord
import jp.n624.takupoke.core.materials.MaterialSource
import jp.n624.takupoke.core.pdf.PDFAnalysis
import jp.n624.takupoke.core.pdf.PDFEventClassification
import jp.n624.takupoke.core.pdf.PDFEventClassification.EventType
import jp.n624.takupoke.core.pdf.PDFLesson
import jp.n624.takupoke.core.pdf.PDFParseAttempt
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.pdf.PDFSchoolEvent
import jp.n624.takupoke.core.pdf.PDFTimetableSlot
import jp.n624.takupoke.core.special.SpecialScheduleAnalysis
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.special.SpecialScheduleLesson
import jp.n624.takupoke.core.special.TimetableLessonNames
import jp.n624.takupoke.core.timetable.TimetableDaySchedule.DayIssue
import jp.n624.takupoke.core.timetable.TimetableDaySchedule.DocumentNotice
import jp.n624.takupoke.core.timetable.TimetableDaySchedule.DocumentNotice.Cause
import jp.n624.takupoke.core.timetable.TimetableDaySchedule.RequiredDocument
import jp.n624.takupoke.core.timetable.TimetableSchedule.GridBlock
import jp.n624.takupoke.core.timetable.TimetableSchedule.GridBlock.Content
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class TimetableDayScheduleTest {
    private val day = LocalDate.of(2032, 4, 5)
    private val name = "1_ZZ"

    @BeforeTest
    fun useJapanese() {
        L10n.language = AppLanguage.JAPANESE
    }

    private fun at(time: String): Instant = Instant.parse("${day.iso8601}T$time+09:00")

    private fun timetable(term: String? = "前期", periods: IntRange = 1..2) = PDFAnalysis(
        kind = MaterialKind.timetable, sourceDigest = "fictional", sourceName = "fictional.pdf", parsedAt = Instant.EPOCH,
        schoolYear = 2032, term = term, events = emptyList(), notices = emptyList(),
        lessons = periods.map {
            PDFLesson(name, 1, it, TimetableLessonNames("架空科目A", teacher = "架空教員A", room = "架空教室A"), "", 1)
        },
    )

    private fun events(vararg events: PDFSchoolEvent) = PDFAnalysis(
        kind = MaterialKind.events, sourceDigest = "fictional", sourceName = "fictional", parsedAt = Instant.EPOCH,
        schoolYear = 2032, lessons = emptyList(), events = events.toList(), notices = emptyList(),
    )

    private fun event(date: LocalDate, tag: String, type: EventType? = null, weekday: Int? = null, title: String = "架空行事A") =
        PDFSchoolEvent(
            date = date.iso8601, scope = "全クラス", title = title, page = 0, apiTag = tag,
            classification = type?.let { PDFEventClassification(it, weekday) },
        )

    private fun change(note: String = "補講", period: String = "1,2", date: LocalDate = day) = ScheduleChange(
        changeDate = date.iso8601, className = name, period = period, beforeSubject = "架空科目A", afterSubject = "架空科目B",
        teacher = "架空教員B", room = "架空教室B", note = note, rawText = "", canonicalText = "",
    )

    private fun changes(vararg rows: ScheduleChange) = ChangeAnalysis(
        sourceDigest = "fictional", sourceName = "fictional.xlsx", defaultYear = 2032, parsedAt = Instant.EPOCH, records = rows.toList(),
    )

    private fun special(kind: SpecialScheduleKind, clocks: List<String>, joined: Boolean = false) = SpecialScheduleAnalysis(
        kind = kind, sourceDigest = "fictional-${kind.name}", sourceName = "fictional.pdf", parsedAt = Instant.EPOCH, schoolYear = 2032,
        coveredDates = listOf(day.iso8601), coveredClasses = listOf(name),
        periodTimes = clocks.withIndex().associate { it.index + 1 to it.value },
        lessons = clocks.mapIndexed { index, clock ->
            SpecialScheduleLesson(
                date = day.iso8601, className = name, period = index + 1,
                spanStart = if (joined) 1 else index + 1, spanEnd = if (joined) clocks.size else index + 1,
                timeRange = if (joined) clocks.first().substringBefore("〜") + "〜" + clocks.last().substringAfter("〜") else clock,
                lines = listOf("架空特別科目A", "架空教員A"), page = 1,
            )
        },
        dedicatedTimeDate = if (kind == SpecialScheduleKind.examReturn) day.iso8601 else null,
    )

    private fun schedule(
        timetable: PDFAnalysis? = timetable(),
        changes: ChangeAnalysis? = null,
        events: PDFAnalysis? = null,
        specials: List<SpecialScheduleAnalysis> = emptyList(),
        includesChanges: Boolean = true,
    ) = TimetableDaySchedule(timetable, changes, events, specials, includesChanges)

    private fun TimetableDaySchedule.cards() = blocks(day, name, international = false)

    @Test
    fun mergedLessonsUseExactBoundaries() {
        val schedule = schedule()
        val block = schedule.cards().single()
        assertEquals(2, block.endPeriod)
        assertEquals("08:50〜10:20", schedule.cardTime(block, day, name))
        for ((time, expected) in listOf("08:49:59" to false, "08:50:00" to true, "10:19:59" to true, "10:20:00" to false)) {
            assertEquals(expected, schedule.isInProgress(block, day, name, at(time)), time)
        }
        assertFalse(schedule.isInProgress(block, day, name, at("09:00:00").plusSeconds(86_400)))
        assertEquals(day.minusDays(1), TimetableDaySchedule.schoolDay(Instant.parse("2032-04-04T14:59:59Z")))
        assertEquals(day, TimetableDaySchedule.schoolDay(Instant.parse("2032-04-04T15:00:00Z")))
    }

    @Test
    fun breaksStayOutsideLessonsUnlessTheSourceGivesOneTime() {
        val plain = schedule(timetable(periods = 1..3))
        val block = plain.cards().single()
        assertEquals(listOf(530 until 575, 575 until 620, 630 until 675), plain.activityMinuteRanges(block, day, name))
        assertFalse(plain.isInProgress(block, day, name, at("10:25:00")))
        for (kind in SpecialScheduleKind.entries) {
            val source = special(kind, listOf("08:50〜09:35", "09:50〜10:35", "10:50〜11:35"), joined = true)
            val schedule = schedule(specials = listOf(source))
            assertEquals(listOf(530 until 695), schedule.activityMinuteRanges(schedule.cards().single(), day, name))
        }
    }

    @Test
    fun theLastMakeupWinsAndACancellationIsNeverInProgress() {
        val cancelled = change("休講")
        val makeup = change()
        val schedule = schedule(changes = changes(cancelled, makeup))
        val block = schedule.cards().single()
        assertEquals(makeup, assertIs<Content.Change>(block.content).change)
        assertTrue(schedule.isInProgress(block, day, name, at("09:00:00")))
        assertFalse(schedule.isInProgress(GridBlock(1, 2, Content.Change(cancelled)), day, name, at("09:00:00")))
        assertIs<Content.Normal>(schedule(changes = changes(makeup), includesChanges = false).cards().single().content)
    }

    @Test
    fun canonicallyEquivalentExamNamesKeepBothClocksAndTheBreak() {
        val source = special(SpecialScheduleKind.exam, listOf("09:00〜09:40", "09:50〜10:30"))
        val lessons = source.lessons.zip(listOf("ガ", "カ\u3099")) { lesson, name ->
            lesson.copy(lines = listOf("架空科目$name", "架空教員$name", "架空教室$name"))
        }
        val schedule = schedule(specials = listOf(source.copy(lessons = lessons)))
        val block = schedule.cards().single()
        assertEquals("09:00〜10:30", schedule.cardTime(block, day, name))
        assertEquals(listOf(540 until 580, 590 until 630), schedule.activityMinuteRanges(block, day, name))
        assertTrue(schedule.isInProgress(block, day, name, at("09:20:00")))
        assertFalse(schedule.isInProgress(block, day, name, at("09:45:00")))
    }

    @Test
    fun mergedSpecialDetailsKeepTheInstructionsOfEachPeriod() {
        for (kind in SpecialScheduleKind.entries) {
            val source = special(kind, listOf("09:00〜09:40", "09:50〜10:30"))
            val lessons = source.lessons.map { it.copy(lines = it.lines + listOf("架空教室A", "架空持ち物${it.period}")) }
            val special = source.copy(lessons = lessons, consecutiveTimes = mapOf("1-2" to "09:00〜10:30"))
            val schedule = schedule(specials = listOf(special))
            val home = HomeSchedule(TimetablePresentation(schedule, null), day, listOf(name), international = false)
            val block = home.groups.single().blocks.single()
            val detail = assertIs<HomeSchedule.Selection.Special>(home.selection(block, name)).selection
            assertEquals(mapOf(lessons[0].lines to listOf(1), lessons[1].lines to listOf(2)), detail.originalCells)
            assertEquals(listOf(540 until 630), schedule.activityMinuteRanges(block, day, name))
        }
    }

    @Test
    fun emptyRowsRespectExamClocksAndNeverCoverAConfirmedLesson() {
        val source = special(SpecialScheduleKind.exam, listOf("08:00〜08:35", "08:40〜09:15", "09:20〜09:55"))
        val exam = source.copy(lessons = source.lessons.takeLast(1), periodTimes = source.periodTimes - 2)
        val schedule = schedule(specials = listOf(exam))
        val rows = schedule.personalEventPeriods(day, listOf(day), 3, listOf(name), international = false)
        assertEquals(listOf(480 until 515, null, 560 until 595), rows)
    }

    @Test
    fun differentDocumentsKeepTheirOwnTimesWhileSharedTimesAreUnknown() {
        val exam = special(SpecialScheduleKind.exam, listOf("09:00〜09:20", "09:20〜09:40"))
        val returns = special(SpecialScheduleKind.examReturn, listOf("10:00〜10:10", "10:10〜10:20"))
        val both = schedule(specials = listOf(exam, returns))
        val times = both.cards().associate { assertIs<Content.Special>(it.content).item.kind to both.cardTime(it, day, name) }
        assertEquals(mapOf(SpecialScheduleKind.exam to "09:00〜09:40", SpecialScheduleKind.examReturn to "10:00〜10:20"), times)
        assertNull(both.commonPeriodTime(1, listOf(day), listOf(name), international = false))
        assertEquals(listOf<String?>(null), both.changeTimeRanges(change()))
        val one = schedule(specials = listOf(exam))
        assertEquals("09:00〜09:20", one.commonPeriodTime(1, listOf(day), listOf(name), international = false))
        assertEquals(listOf<String?>("09:00〜09:40"), one.changeTimeRanges(change()))
        val withoutTimes = exam.copy(periodTimes = emptyMap(), lessons = exam.lessons.map { it.copy(timeRange = null) })
        val unknown = schedule(specials = listOf(withoutTimes))
        assertNull(unknown.cardTime(unknown.cards().first(), day, name))
    }

    @Test
    fun missingExamNeverBorrowsNormalTimes() {
        for ((tag, kind) in listOf("テスト" to SpecialScheduleKind.exam, "テスト返却" to SpecialScheduleKind.examReturn)) {
            val schedule = schedule(changes = changes(change()), events = events(event(day, tag, EventType.special)))
            val block = schedule.cards().first()
            assertNull(schedule.cardTime(block, day, name))
            assertFalse(schedule.isInProgress(block, day, name, at("09:00:00")))
            assertEquals(1, schedule.missingMessages(day, name).size)
            assertEquals(listOf<RequiredDocument>(RequiredDocument.Special(kind)), schedule.missingDocuments(day, name).map { it.document })
        }
    }

    @Test
    fun missingTimetableTermAndClassDifferFromADayWithoutLessons() {
        val issues = listOf(null, timetable(term = null), timetable(term = "後期"), timetable()).map { source ->
            schedule(source).dayIssues(day, listOf("2_ZZ")).map { it.issue }
        }
        assertEquals(
            listOf(DayIssue.TimetableMissing, DayIssue.TermUnknown, DayIssue.OutsideTerm, DayIssue.ClassMissing).map { listOf(it) },
            issues,
        )
        val holiday = schedule(null, events = events(event(day, "授業なし", EventType.noClass)))
        assertTrue(holiday.missingMessages(day, name).isEmpty())
        assertTrue(holiday.cards().isEmpty())
    }

    @Test
    fun weekIssuesJoinDatesWithTheSameClasses() {
        val dates = (0L..4L).map { day.plusDays(it) }
        val classes = listOf("1_1", "1_IT")
        val events = events(
            event(dates[0], "テスト"), event(dates[2], "テスト"), event(dates[4], "テスト"),
            event(dates[2], "テスト返却"), event(dates[4], "テスト返却"),
            event(dates[0], "曜日振替", EventType.weekdayOverride, 2), event(dates[0], "曜日振替", EventType.weekdayOverride, 3),
        )
        val normal = timetable().copy(lessons = emptyList(), strictTimetableSlots = classes.map { PDFTimetableSlot(it, 2, 1) })
        val exam = special(SpecialScheduleKind.exam, emptyList())
            .copy(coveredDates = listOf(dates[2].iso8601), coveredClasses = listOf("1_IT"))
        val schedule = schedule(normal, events = events, specials = listOf(exam), includesChanges = false)
        val issues = schedule.weekIssues(dates, classes)
        assertEquals(
            listOf(
                DayIssue.WeekdayOverride, DayIssue.Special(SpecialScheduleKind.exam), DayIssue.Special(SpecialScheduleKind.examReturn),
            ),
            issues.map { it.issue },
        )
        assertEquals(listOf(listOf(dates[0], dates[4]), listOf(dates[2])), issues[1].scopes.map { it.dates })
        assertEquals("4月5日、4月9日（1-1・1-IT）、4月7日（1-1）", issues[1].scopeLabel)
        assertTrue(schedule.missingDocuments(dates[1], "1_1").isEmpty())
    }

    @Test
    fun noticesTellFailureCancellationAndPreviousResultsApart() {
        val key = MaterialKind.timetable.rawValue
        fun notice(state: MaterialLibraryState) = DocumentNotice.material(state, MaterialKind.timetable, 2032)
        val attempt = AcquisitionAttempt(Instant.EPOCH, failure = "架空取得失敗")
        assertEquals(Cause.unselected, notice(MaterialLibraryState())?.cause)
        assertEquals(Cause.acquisitionFailure, notice(MaterialLibraryState(attempts = mapOf(key to attempt)))?.cause)
        val cancelled = notice(MaterialLibraryState(attempts = mapOf(key to attempt.copy(cancelled = true))))
        assertEquals(Cause.cancelled, cancelled?.cause)
        assertEquals(false, cancelled?.showsWarning)

        val record = MaterialRecord(
            kind = MaterialKind.timetable, source = MaterialSource(), originalName = "fictional.pdf", storedName = "fictional.pdf",
            byteCount = 10, digest = "fictional", acquiredAt = Instant.EPOCH,
        )
        val selected = MaterialLibraryState(records = listOf(record))
        assertEquals(Cause.pending, notice(selected)?.cause)
        val failure = PDFParseAttempt(Instant.EPOCH, sourceDigest = "fictional", failure = PDFParseError(PDFParseError.Code.unsupported))
        val failed = selected.copy(pdfParseAttempts = mapOf(key to failure))
        assertEquals(DocumentNotice(Cause.analysisFailure, hasPrevious = false), notice(failed))
        val previous = mapOf(key to timetable().copy(sourceDigest = "previous-fictional"))
        assertEquals(DocumentNotice(Cause.analysisFailure, hasPrevious = true), notice(failed.copy(pdfAnalyses = previous)))
        assertEquals(DocumentNotice(Cause.previous, hasPrevious = true), notice(selected.copy(pdfAnalyses = previous)))
        assertNull(notice(selected.copy(pdfAnalyses = mapOf(key to timetable()))))
    }

    @Test
    fun internationalLessonsAreHiddenByPrefixAndRule() {
        val rule: InternationalStudentRule = { subject, className, _ -> subject == "架空科目A" && className == name }
        assertTrue(schedule().blocks(day, name, international = false, matchedByRule = rule).isEmpty())
        assertEquals(1, schedule().blocks(day, name, international = true, matchedByRule = rule).size)
        assertTrue(TimetableSchedule.isInternationalStudentSubject(" 留架空科目"))
        // A hidden cancellation must not replace the visible lesson.
        val hidden = change("休講").copy(beforeSubject = "留架空科目", afterSubject = "")
        assertIs<Content.Normal>(schedule(changes = changes(hidden)).cards().single().content)
    }

    @Test
    fun conflictingWeekdayOverridesFallBackToTheRealWeekday() {
        fun override(weekday: Int) = event(day, "曜日振替", EventType.weekdayOverride, weekday)
        val conflicting = TimetableSchedule.dayPlan(day, events(override(2), override(3)))
        assertEquals("曜日振替を確定できません", conflicting.weekdayOverrideWarning)
        assertNull(conflicting.weekdayOverride)
        assertEquals(2, TimetableSchedule.dayPlan(day, events(override(2), override(2))).weekdayOverride)
        assertEquals(1, schedule(events = events(override(2), override(3))).cards().size)
        assertTrue(schedule(events = events(override(2))).cards().isEmpty())
    }

    @Test
    fun fullDayTitlesAreNotRepeatedInTheHeader() {
        val plan = TimetableSchedule.dayPlan(
            day,
            events(
                event(day, "補講日", EventType.supplementary, title = "架空補講日A"), event(day, "行事", title = "架空行事B"),
                event(day, "行事メモ", title = "架空メモC"),
            ),
        )
        assertEquals("架空補講日A", TimetableSchedule.fullDayEventTitle(plan, hasCards = false))
        assertNull(TimetableSchedule.fullDayEventTitle(plan, hasCards = true))
        assertEquals(listOf("架空行事B"), plan.headerEvents(hasFullDayCard = true).map { it.title })
        assertEquals(listOf("架空補講日A", "架空行事B"), plan.headerEvents(hasFullDayCard = false).map { it.title })
    }

    @Test
    fun uncertainEventRangeCoversOnlyItsFirstDay() {
        val certain = event(day, "行事").copy(endDate = day.plusDays(2).iso8601)
        val uncertain = certain.copy(periodNeedsReview = true)
        fun days(event: PDFSchoolEvent) = (0L..3L).count { TimetableSchedule.events(day.plusDays(it), events(event)).isNotEmpty() }
        assertEquals(3, days(certain))
        assertEquals(1, days(uncertain))
    }

    @Test
    fun reachableWeeksEndAtTheFirstWeekWithoutData() {
        val rows = listOf(5, 12, 26).map { change(date = LocalDate.of(2026, 10, it)) }.toTypedArray()
        fun bounds(day: LocalDate, includesChanges: Boolean) = TimetableSchedule.reachableWeekBounds(
            day, listOf(name), timetable = null, changes = changes(*rows), events = null, includesChanges = includesChanges,
        )
        val september = LocalDate.of(2026, 9, 24)
        assertEquals(LocalDate.of(2026, 3, 30)..LocalDate.of(2026, 10, 12), bounds(september, includesChanges = true))
        assertEquals(LocalDate.of(2026, 9, 28), bounds(september, includesChanges = false).endInclusive)
        val october = LocalDate.of(2026, 10, 1)
        assertEquals(LocalDate.of(2026, 9, 28)..LocalDate.of(2027, 3, 29), bounds(october, includesChanges = false))
    }

    @Test
    fun sourceIndexAnswersLikeTheOriginalFiles() {
        val normal = timetable(periods = 1..8)
        val changes = changes(change("休講"), change(period = "1,3"), change(date = day.plusDays(7)))
        val events = events(event(day.plusDays(7), "授業なし", EventType.noClass))
        val specials = listOf(special(SpecialScheduleKind.exam, listOf("09:00〜09:40")))
            .map { it.copy(coveredDates = listOf(day.plusDays(14).iso8601), lessons = emptyList()) }
        val index = TimetableSchedule.SourceIndex(normal, changes, events, specials)
        for (offset in -7L..28L) {
            val date = day.plusDays(offset)
            assertEquals(TimetableSchedule.dayPlan(date, events), index.plan(date))
            for (period in TimetablePeriods.all) {
                val expected = TimetableSchedule.slot(date, period, name, normal, changes, true, events, specials)
                assertEquals(expected, index.slot(date, period, name, includesChanges = true), "$date $period")
            }
        }
        for (offset in 0L until 520L) for (period in 1..8) index.slot(day.plusDays(offset), period, name, includesChanges = true)
        assertTrue(index.cachedPlanCount <= 512 && index.cachedSlotCount <= 4096)
    }

    @Test
    fun projectionCacheRebuildsForNewSourcesAndStopsWhileSuspended() {
        val cache = TimetableProjectionCache()
        val key = TimetableProjectionCache.Key(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID())
        var builds = 0
        val build = {
            builds += 1
            TimetableSchedule.SourceIndex(timetable(), null, null, emptyList())
        }
        val first = cache.sourceIndex(key, build)
        assertSame(first, cache.sourceIndex(key, build))
        cache.suspend()
        assertTrue(cache.sourceIndex(key, build).slot(day, 1, name, includesChanges = true).baseLessons.isEmpty())
        assertEquals(1, builds)
        cache.resume()
        assertNotSame(first, cache.sourceIndex(key, build))
        cache.sourceIndex(key.copy(materials = UUID.randomUUID()), build)
        assertEquals(3, builds)
    }

    @Test fun overlappingSpecialCardsKeepIndividualProgressInEitherOrder() {
        val exam = special(SpecialScheduleKind.exam, listOf("09:00〜09:40"))
        val returns = special(SpecialScheduleKind.examReturn, listOf("10:00〜10:20"))
        val matching = special(SpecialScheduleKind.examReturn, listOf("09:00〜09:40"))
        for (sources in listOf(listOf(exam), listOf(returns), listOf(exam, returns), listOf(returns, exam), listOf(exam, matching))) {
            val schedule = schedule(specials = sources)
            val blocks = schedule.cards()
            assertEquals(sources.size, blocks.size)
            val expected = sources.associate { it.kind to it.periodTimes.getValue(1) }
            assertEquals(expected, blocks.associate { block ->
                assertEquals(1..1, block.startPeriod..block.endPeriod)
                val kind = assertIs<Content.Special>(block.content).item.kind
                assertEquals(expected.getValue(kind) == "09:00〜09:40", schedule.isInProgress(block, day, name, at("09:10:00")))
                kind to schedule.cardTime(block, day, name)
            })
            val common = expected.values.distinct().singleOrNull()
            assertEquals(common, schedule.commonPeriodTime(1, listOf(day), listOf(name), false))
            assertEquals(common, schedule.cardTime(GridBlock(1, 1, Content.Change(change())), day, name))
        }
    }

    @Test fun mergedCardsNeverBorrowAnotherDocumentsClock() {
        for (joined in listOf(false, true)) {
            val exam = special(SpecialScheduleKind.exam, listOf("09:00〜09:20", "09:20〜09:40"), joined)
            val returns = special(SpecialScheduleKind.examReturn, listOf("10:00〜10:10", "10:10〜10:20"), joined)
            val schedule = schedule(specials = listOf(exam, returns))
            val cards = schedule.cards()
            assertEquals(listOf(1..2, 1..2), cards.map { it.startPeriod..it.endPeriod })
            assertEquals(mapOf(exam.kind to "09:00〜09:40", returns.kind to "10:00〜10:20"), cards.associate {
                assertIs<Content.Special>(it.content).item.kind to schedule.cardTime(it, day, name)
            })
            assertEquals(listOf<String?>(null), schedule.changeTimeRanges(change()))
        }
    }

    @Test fun replacementsSplitMergedSpecialsOnlyAtTheReplacedPeriods() {
        val clocks = listOf("08:50〜09:35", "09:50〜10:35", "10:50〜11:35")
        val cases = mapOf(
            emptyList<Int>() to listOf(1..3), listOf(1) to listOf(1..1, 2..3), listOf(3) to listOf(1..2, 3..3),
            listOf(2) to listOf(1..1, 2..2, 3..3), listOf(1, 3) to listOf(1..1, 2..2, 3..3),
        )
        for (kind in SpecialScheduleKind.entries) {
            val source = special(kind, clocks, joined = true)
            for ((replaced, ranges) in cases) {
                val rows = replaced.map { change(period = it.toString()) }
                val schedule = schedule(null, changes(*rows.toTypedArray()), specials = listOf(source))
                val cards = schedule.cards()
                assertEquals(ranges, cards.map { it.startPeriod..it.endPeriod })
                assertEquals(rows, cards.mapNotNull { (it.content as? Content.Change)?.change })
                for (block in cards) {
                    val expected = clocks[block.startPeriod - 1].substringBefore("〜") + "〜" + clocks[block.endPeriod - 1].substringAfter("〜")
                    assertEquals(expected, schedule.cardTime(block, day, name))
                    assertEquals(block.startPeriod == 1, schedule.isInProgress(block, day, name, at("09:00:00")))
                    if (block.startPeriod !in replaced) assertEquals(kind, assertIs<Content.Special>(block.content).item.kind)
                }
                assertEquals(List(3) { "08:50〜11:35" }, source.lessons.map { it.timeRange })
            }
            val missing = source.copy(periodTimes = emptyMap())
            val schedule = schedule(specials = listOf(missing))
            val item = TimetableSchedule.SpecialItem(kind, missing.lessons[1], "08:50〜11:35")
            assertNull(schedule.cardTime(GridBlock(2, 2, Content.Special(item)), day, name))
            assertNull(schedule.commonPeriodTime(2, listOf(day), listOf(name), false))
        }
    }

    @Test fun changesJoinAdjacentExamSlotsButKeepDisjointSlotsSeparate() {
        for (kind in SpecialScheduleKind.entries) for (joined in listOf(true, false)) {
            val source = special(kind, listOf("09:10〜09:30", "09:30〜09:50"), joined)
                .copy(coveredDates = listOf(day.iso8601, day.plusDays(1).iso8601))
            val original = schedule(specials = listOf(source))
            val block = original.cards().single()
            assertEquals(1..2, block.startPeriod..block.endPeriod)
            assertEquals("09:10〜09:50", original.cardTime(block, day, name))
            val updated = schedule(changes = changes(change()), specials = listOf(source))
            val replacement = updated.cards().single()
            assertEquals(1..2, replacement.startPeriod..replacement.endPeriod)
            assertEquals(change(), assertIs<Content.Change>(replacement.content).change)
            assertEquals("09:10〜09:50", updated.cardTime(replacement, day, name))
            assertFalse(updated.isInProgress(replacement, day, name, at("09:00:00")))
            assertEquals(listOf("09:10〜09:50"), updated.changeTimeRanges(change()))
            if (kind == SpecialScheduleKind.examReturn) assertEquals("08:50〜09:35", source.periodTime(day.plusDays(1).iso8601, 1))
        }
        val disjoint = change(period = "1,3")
        assertEquals(listOf(1, 3), disjoint.detailPeriods)
        assertEquals(listOf("08:50〜09:35", "10:30〜11:15"), schedule().changeTimeRanges(disjoint))
        assertTrue(schedule().changeTimeRanges(change(period = "1,1")).isEmpty())
        val missing = schedule(events = events(event(day, "テスト", EventType.special)))
        assertEquals(listOf<String?>(null), missing.changeTimeRanges(change()))
        val sunday = day.plusDays(6)
        assertEquals(day, sunday.monday)
        assertEquals(day.plusDays(7), sunday.displayWeekStart)
    }

    @Test fun missingDocumentsDistinguishUnavailableTimetablesFromHolidays() {
        for (source in listOf(null, timetable(term = null), timetable(term = "後期"))) {
            val schedule = schedule(source)
            assertTrue(schedule.missingMessages(day, name).isNotEmpty())
            assertEquals(listOf<RequiredDocument>(RequiredDocument.Timetable), schedule.missingDocuments(day, name).map { it.document })
            assertTrue(schedule.cards().isEmpty())
        }
        assertTrue(schedule().missingMessages(day, "2_ZZ").isNotEmpty())
        val holiday = schedule(null, events = events(event(day, "授業なし", EventType.noClass)))
        assertTrue(holiday.missingDocuments(day, name).isEmpty())
        assertTrue(holiday.missingMessages(day, name).isEmpty())
        assertTrue(holiday.cards().isEmpty())
    }
}
