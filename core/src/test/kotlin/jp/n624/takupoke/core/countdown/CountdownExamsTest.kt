package jp.n624.takupoke.core.countdown

import java.time.Instant
import jp.n624.takupoke.core.changes.ChangeAnalysis
import jp.n624.takupoke.core.changes.ChangeUnresolvedTargets
import jp.n624.takupoke.core.changes.RetainedChangeEdition
import jp.n624.takupoke.core.changes.ScheduleChange
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.common.dateInJapan
import jp.n624.takupoke.core.materials.AcquisitionAttempt
import jp.n624.takupoke.core.materials.FileOperationState
import jp.n624.takupoke.core.materials.MaterialError
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.materials.MaterialLibraryState
import jp.n624.takupoke.core.materials.MaterialRecord
import jp.n624.takupoke.core.materials.MaterialSource
import jp.n624.takupoke.core.materials.SpecialSchedulesModelState
import jp.n624.takupoke.core.special.SpecialScheduleAnalysis
import jp.n624.takupoke.core.special.SpecialScheduleAvailability
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.special.SpecialScheduleLesson
import jp.n624.takupoke.core.special.SpecialScheduleRecord
import jp.n624.takupoke.core.special.SpecialScheduleSource
import jp.n624.takupoke.core.timetable.ArtElective
import jp.n624.takupoke.core.timetable.TimetableDaySchedule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CountdownExamsTest {
    private val time = Instant.EPOCH

    private fun issue(
        state: MaterialLibraryState, ready: Boolean = true, failed: Boolean = false, year: Int = 2032, rejected: Boolean = false,
    ) = CountdownAvailability.classExamInputIssue(state, ready, failed, year, rejected)

    @Test fun `class exam distinguishes absent, unloaded and unconfirmed changes`() {
        val empty = MaterialLibraryState()
        assertEquals(CountdownAvailability.loading, issue(empty, ready = false))
        assertEquals(CountdownAvailability.analysisFailed, issue(empty, ready = false, rejected = true))
        assertEquals(CountdownAvailability.changesUnavailable, issue(empty, ready = false, failed = true))
        assertNull(issue(empty))
        val acquired = empty.copy(
            records = listOf(
                MaterialRecord(
                    MaterialKind.changes, MaterialSource(selectionID = "fictional"), "fictional.xlsx", "fictional.xlsx", 10,
                    "fictional", acquiredAt = time,
                ),
            ),
        )
        assertEquals(CountdownAvailability.changesUnconfirmed, issue(acquired))
        val analysed = acquired.copy(changeAnalysis = changes(emptyList()))
        assertNull(issue(analysed, failed = true))
        assertEquals(CountdownAvailability.changesUnconfirmed, issue(analysed, year = 2033))
    }

    @Test fun `an interrupted opening does not mask a failure or deletion in the other store`() {
        val today = day("2032-06-07")
        val failure = FileOperationState(failed = true)
        val stopped = failure.copy(lastOperationWasCancelled = true)
        fun availability(regular: FileOperationState, special: FileOperationState) = selectedClassCards(
            CountdownAutomatic(enabled = true, mode = CountdownExamMode.selectedClass), CountdownClassSelection(listOf("1_1"), false),
            CountdownExamSources(
                MaterialLibraryState(), regular.ready, regular.documentFailed, 2032,
                SpecialSchedulesModelState(operation = special).countdownAvailability, emptyList(),
            ),
            SchoolDataPeriod(today), today, today.dateInJapan(12)!!,
        ).single().availability
        assertEquals(CountdownAvailability.loading, availability(stopped, stopped))
        assertEquals(CountdownAvailability.analysisFailed, availability(stopped, failure))
        assertEquals(CountdownAvailability.noDocument, availability(stopped, FileOperationState(ready = true)))
        // The exam dates are used without the changes, so only the exams themselves are waited for.
        assertEquals(CountdownAvailability.loading, availability(failure, stopped))
    }

    @Test fun `class exam holds after a failed first acquisition of the changes`() {
        fun attempted(failure: String?, cancelled: Boolean?) = MaterialLibraryState(
            attempts = mapOf(MaterialKind.changes.rawValue to AcquisitionAttempt(time, failure, cancelled)),
        )
        val unavailable = MaterialError.Code.providerReadFailed.diagnosticMessage
        val cancellation = MaterialError.Code.cancelled.diagnosticMessage
        assertNull(issue(attempted(null, null)))
        assertEquals(CountdownAvailability.changesUnavailable, issue(attempted(unavailable, null)))
        assertNull(issue(attempted(cancellation, null)))
        assertEquals(CountdownAvailability.changesUnavailable, issue(attempted(cancellation, false)))
        assertNull(issue(attempted("fictional-cancellation", true)))
    }

    private fun changes(records: List<ScheduleChange>) = ChangeAnalysis(
        sourceDigest = "fictional", sourceName = "fictional.xlsx", defaultYear = 2032, parsedAt = time, records = records,
    )

    private fun change(date: String, className: String, period: String, before: String, after: String, note: String = "") =
        ScheduleChange(date, className, period, before, after, "", "", note, "", "")

    private fun lesson(date: String, className: String, period: Int, subject: String) =
        SpecialScheduleLesson(date, className, period, period, period, null, listOf(subject, "架空教員", "架空教室"), 1)

    private fun analysis(kind: SpecialScheduleKind, dates: List<String>, lessons: List<SpecialScheduleLesson>) =
        SpecialScheduleAnalysis(
            kind = kind, sourceDigest = "fictional-${kind.name}", sourceName = "fictional.pdf", parsedAt = time, schoolYear = 2032,
            coveredDates = dates, coveredClasses = listOf("1_1", "1_IT"), periodTimes = emptyMap(), lessons = lessons,
        )

    @Test fun `class exam uses accepted slots, visibility and applied changes`() {
        val date = "2032-05-24"
        val exams = analysis(
            SpecialScheduleKind.exam, listOf(date),
            listOf(
                lesson(date, "1_1", 1, "架空取消科目"), lesson(date, "1_IT", 2, "架空変更前"),
                lesson(date, "1_IT", 3, "架空限定科目"), lesson(date, "1_1", 4, "架空通常試験"),
            ),
        )
        val returns = analysis(SpecialScheduleKind.examReturn, listOf(date), listOf(lesson(date, "1_1", 5, "架空返却科目")))
        val changes = changes(
            listOf(change(date, "1_1", "1", "架空取消科目", "", "休講"), change(date, "1_IT", "2", "架空変更前", "架空変更後")),
        )
        val schedule = TimetableDaySchedule(null, changes, null, listOf(exams, returns), includesChanges = true)
        fun subjects(classes: List<String>, international: Boolean) =
            schedule.examSubjects(day(date), classes, international) { subject, _, _ -> subject == "架空限定科目" }
        assertEquals(listOf("架空通常試験", "架空変更後"), subjects(listOf("1_1", "1_IT"), false))
        assertEquals(listOf("架空変更後", "架空限定科目"), subjects(listOf("1_IT"), true))
        assertTrue(schedule.examSubjects(day(date), listOf("2_IT"), false).isEmpty())
    }

    @Test fun artChoiceAdvancesToTheNextExamTheStudentTakes() {
        val dates = listOf("2032-06-07", "2032-06-08")
        val exams = analysis(
            SpecialScheduleKind.exam, dates,
            listOf(lesson(dates[0], "1_1", 1, "芸術（音楽）"), lesson(dates[1], "1_1", 2, "芸術（美術・書道）")),
        )
        val record = SpecialScheduleRecord(
            SpecialScheduleKind.exam, "fictional.pdf", "fictional.pdf", 10, exams.sourceDigest, day("2032-06-01").dateInJapan()!!, exams,
        )
        val source = SpecialScheduleSource(record.kind, record.originalName, record.storedName, 10, record.digest, record.acquiredAt)
        val available = SpecialScheduleAvailability(true, false, false, mapOf(record.kind to source), mapOf(record.kind to record))
        fun cards(art: ArtElective?) = selectedClassCards(
            CountdownAutomatic(enabled = true, mode = CountdownExamMode.selectedClass), CountdownClassSelection(listOf("1_1"), false, art),
            CountdownExamSources(MaterialLibraryState(), true, false, 2032, available, listOf(exams)),
            SchoolDataPeriod(2032, 1), day(dates.first()), day(dates.first()).dateInJapan(12)!!,
        )
        assertEquals(dates.map(::day), cards(null).map { it.dates?.start })
        assertEquals(day(dates.last()), cards(ArtElective.art).single().dates?.start)
        assertEquals(listOf("芸術（美術・書道）"), cards(ArtElective.calligraphy).single().classSubjects)
        assertEquals(day(dates.first()), cards(ArtElective.music).single().dates?.start)
    }

    @Test fun `each coming exam day of the classes gets its own card`() {
        val dates = listOf("2032-06-07", "2032-06-08", "2032-06-09")
        val exams = analysis(
            SpecialScheduleKind.exam, dates,
            listOf(lesson(dates[0], "1_1", 1, "架空科目A"), lesson(dates[1], "1_1", 1, "架空科目B"), lesson(dates[2], "1_IT", 1, "架空科目C")),
        )
        val record = SpecialScheduleRecord(
            SpecialScheduleKind.exam, "fictional.pdf", "fictional.pdf", 10, exams.sourceDigest, day("2032-06-01").dateInJapan()!!, exams,
        )
        val source = SpecialScheduleSource(
            SpecialScheduleKind.exam, "fictional.pdf", "fictional.pdf", 10, exams.sourceDigest, record.acquiredAt,
        )
        val available = SpecialScheduleAvailability(
            true, false, false, mapOf(SpecialScheduleKind.exam to source), mapOf(SpecialScheduleKind.exam to record),
        )
        fun cards(
            today: String, specials: SpecialScheduleAvailability = available, changes: ChangeAnalysis? = null,
            period: SchoolDataPeriod? = SchoolDataPeriod(2032, 1), changesFailed: Boolean = false,
        ) = selectedClassCards(
            CountdownAutomatic(enabled = true, mode = CountdownExamMode.selectedClass), CountdownClassSelection(listOf("1_1"), false),
            CountdownExamSources(
                MaterialLibraryState(changeAnalysis = changes), !changesFailed, changesFailed, 2032, specials, listOf(exams),
            ),
            period, day(today), day(today).dateInJapan(12)!!,
        )
        val cards = cards("2032-06-07")
        assertEquals(dates.take(2).map(::day), cards.map { it.dates?.start })
        assertEquals(listOf(listOf("架空科目A"), listOf("架空科目B")), cards.map { it.classSubjects })
        assertTrue(cards.all { it.isPrivate && it.availability == CountdownAvailability.available })
        assertEquals(2, cards.map { it.noticeTarget }.toSet().size)
        val changed = cards("2032-06-07", changes = changes(listOf(change(dates[0], "1_1", "1", "架空科目A", "架空科目D"))))
        assertEquals(listOf("架空科目D"), changed.first().classSubjects)
        assertNotEquals(cards.first().noticeTarget, changed.first().noticeTarget)

        fun availability(cards: List<CountdownCard>) = cards.single().availability
        assertEquals(CountdownAvailability.noExam, availability(cards("2032-06-09")))
        assertEquals(CountdownAvailability.expired, availability(cards("2032-10-01")))
        assertEquals(CountdownAvailability.loading, availability(cards("2032-06-07", available.copy(ready = false))))
        assertEquals(CountdownAvailability.notAnalysed, availability(cards("2032-06-07", available.copy(records = emptyMap()))))
        val replaced = available.copy(sources = mapOf(SpecialScheduleKind.exam to source.copy(digest = "fictional-new")))
        cards("2032-06-07", replaced).first().let {
            assertEquals(CountdownAvailability.previousResult, it.availability)
            assertEquals(CountdownCaveat.dateMayHaveChanged, it.caveat)
        }
        assertTrue(cards.all { it.caveat == null })
        val withoutChanges = cards("2032-06-07", changesFailed = true)
        assertEquals(dates.take(2).map(::day), withoutChanges.map { it.dates?.start })
        assertTrue(withoutChanges.all { it.availability == CountdownAvailability.changesUnavailable })
        assertEquals(CountdownAvailability.loading, availability(cards("2032-06-07", period = null)))
    }

    @Test fun `shared exams use the confirmed subjects and clock while separate exams keep both changes`() {
        val date = "2032-05-24"
        val selection = listOf("1_1", "1_IT")
        val scope = ChangeUnresolvedTargets.Scope(2032, listOf("1"), ChangeUnresolvedTargets.Scope.Reason.undefinedSchoolYear)
        val pending = ChangeUnresolvedTargets(3, date, "1", scope, emptyList(), original = "架空要確認", readableOriginal = "架空要確認")
        for (shared in listOf(true, false)) {
            val other = if (shared) "架空共有試験" else "架空別試験"
            val exams = analysis(SpecialScheduleKind.exam, listOf(date), listOf(
                lesson(date, "1_1", 1, "架空共有試験").copy(timeRange = "09:00〜09:40"),
                lesson(date, "1_IT", 1, other).copy(timeRange = "10:00〜10:40"),
                lesson(date, "1_IT", 2, "架空別時限試験").copy(timeRange = "11:00〜11:40"),
            ))
            val retained = change(date, "1_IT", "1", other, "架空前回変更", "変更")
            val previous = RetainedChangeEdition("old", "previous.xlsx", ChangeAnalysis.parserVersion, 2032,
                Instant.EPOCH, records = listOf(retained))
            for (cancelled in listOf(false, true)) {
                val confirmed = change(date, "1_1", "1", "架空共有試験", if (cancelled) "" else "架空確定変更", if (cancelled) "休講" else "変更")
                val current = changes(listOf(confirmed)).copy(unresolvedTargets = listOf(pending), retainedEditions = listOf(previous))
                val schedule = TimetableDaySchedule(null, current, null, listOf(exams), includesChanges = true)
                val expected = buildList {
                    if (!cancelled) add("架空確定変更")
                    if (!shared) add("架空前回変更")
                    add("架空別時限試験")
                }
                assertEquals(expected, schedule.examSubjects(day(date), selection, false))
                assertEquals(if (shared) "09:00〜09:40" else null, schedule.commonPeriodTime(1, listOf(day(date)), selection, false))
                assertEquals(listOf("架空前回変更", "架空別時限試験"), schedule.examSubjects(day(date), listOf("1_IT"), false))
                assertEquals("10:00〜10:40", schedule.commonPeriodTime(1, listOf(day(date)), listOf("1_IT"), false))
            }
        }
    }
}
