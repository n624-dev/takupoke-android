package jp.n624.takupoke.core.times

import jp.n624.takupoke.core.common.HttpResponse
import jp.n624.takupoke.core.common.MemoryDocumentStore
import jp.n624.takupoke.core.common.SchoolDate
import jp.n624.takupoke.core.common.iso8601
import jp.n624.takupoke.core.mapping.MappingRevisionResult
import jp.n624.takupoke.core.mapping.StubNetwork
import jp.n624.takupoke.core.mapping.fictionalLesson
import jp.n624.takupoke.core.mapping.fictionalTimetable
import jp.n624.takupoke.core.mapping.path
import jp.n624.takupoke.core.special.SpecialScheduleAnalysis
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.special.SpecialScheduleLesson
import jp.n624.takupoke.core.timetable.TimetableDaySchedule
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class TimetableTimesTest {
    private val day = assertNotNull(SchoolDate(iso8601 = "2032-04-05"))
    private val periods = (1..8).map { TimetableTimes.Period(it, "%02d:00".format(it + 7), "%02d:40".format(it + 7)) }
    private val custom = times(1, day.iso8601, periods)

    private fun times(version: Int, date: String, periods: List<TimetableTimes.Period>) =
        TimetableTimes(version, listOf(TimetableTimes.Day(date, periods)))

    private fun schedule(specials: List<SpecialScheduleAnalysis> = emptyList()): TimetableDaySchedule {
        val lessons = (1..5).flatMap { weekday -> (1..2).map { fictionalLesson("3_XY", "架空科目A", weekday, it) } }
        return TimetableDaySchedule(fictionalTimetable(lessons), null, null, specials, includesChanges = true, customTimes = custom)
    }

    @Test fun dateSpecificTimeAndContinuousRange() {
        custom.validated()
        val schedule = schedule()
        assertEquals("08:00〜09:40", schedule.normalTime(1, 2, day))
        assertEquals("08:50〜09:35", schedule.normalTime(1, 1, day.plusDays(1)))
        val block = schedule.blocks(day, "3_XY", international = false).first()
        assertEquals("08:00〜09:40", schedule.cardTime(block, day, "3_XY"))
    }

    @Test fun weekColumnHidesConflictingClockAndIgnoresEmptyDays() {
        val schedule = schedule()
        fun time(period: Int, vararg offsets: Long) =
            schedule.commonPeriodTime(period, offsets.map { day.plusDays(it) }, listOf("3_XY"), international = false)
        assertEquals("08:00〜08:40", time(1, 0))
        assertNull(time(1, 0, 1))
        assertEquals("08:00〜08:40", time(1, 0, 5))
        assertNull(time(8, 0))
    }

    @Test fun pdfClockHasPriorityOverDistributedClock() {
        val lesson = SpecialScheduleLesson(day.iso8601, "3_XY", 1, 1, 1, "12:00〜12:30", listOf("架空試験A"), 1)
        val exam = SpecialScheduleAnalysis(
            kind = SpecialScheduleKind.exam, sourceDigest = "fictional", sourceName = "fictional.pdf", parsedAt = Instant.now(),
            schoolYear = 2032, coveredDates = listOf(day.iso8601), coveredClasses = listOf("3_XY"),
            periodTimes = mapOf(1 to "12:00〜12:30"), lessons = listOf(lesson),
        )
        val schedule = schedule(listOf(exam))
        val slot = schedule.sourceIndex.slot(day, 1, "3_XY", includesChanges = true)
        assertEquals("12:00〜12:30", schedule.slotTime(slot, day, "3_XY", 1))
    }

    @Test fun malformedTimesAreRejected() {
        val overlapping = periods.map { if (it.period == 2) TimetableTimes.Period(2, "08:10", "08:20") else it }
        for (wrong in listOf(
            TimetableTimes(2, emptyList()), times(1, "2032-02-30", periods), times(1, day.iso8601, emptyList()),
            times(1, day.iso8601, overlapping),
        )) assertFailsWith<TimetableTimesError.InvalidData> { wrong.validated() }
    }

    @Test fun downloadNeedsAuthenticationAndTheExpectedRevision() = runTest {
        val revision = "T".repeat(43)
        val network = StubNetwork { request ->
            when {
                request.path == "/timetable-times-revision" -> HttpResponse(200, mapOf("ETag" to "\"$revision\""))
                request.headers["Authorization"] != "Bearer synthetic-token" -> HttpResponse(401)
                else -> HttpResponse(
                    200, mapOf("Content-Type" to "application/json", "X-Timetable-Times-Revision" to revision),
                    Json.encodeToString(TimetableTimes.serializer(), custom).encodeToByteArray(),
                )
            }
        }
        val service = TimetableTimesService(network, "https://times.example.test")
        assertEquals(MappingRevisionResult.Available(revision), service.revision(installed = null))
        assertEquals(custom, service.download("synthetic-token", revision).data)
        assertFailsWith<TimetableTimesError.Changed> { service.download("synthetic-token", "U".repeat(43)) }
        assertFailsWith<TimetableTimesError.Authentication> { service.download("invalid", revision) }
    }

    @Test fun unreadableSavedTimesRemainReportedUntilAValidatedDownload() = runTest {
        val documents = MemoryDocumentStore()
        val damaged = "{fictional-invalid-saved-times".encodeToByteArray()
        documents.write("times/saved", damaged)
        val revision = "T".repeat(43)
        val network = StubNetwork { request ->
            when {
                request.path == "/timetable-times-revision" -> HttpResponse(200, mapOf("ETag" to "\"$revision\""))
                request.headers["Authorization"] != "Bearer synthetic-token" -> HttpResponse(401)
                else -> HttpResponse(200, mapOf("Content-Type" to "application/json", "X-Timetable-Times-Revision" to revision),
                    Json.encodeToString(TimetableTimes.serializer(), custom).encodeToByteArray())
            }
        }
        suspend fun load() = TimetableTimesModel(documents, backgroundScope, network, "https://times.example.test",
            StandardTestDispatcher(testScheduler)).also {
            it.loadIfNeeded()
            it.waitForLoad()
        }
        val model = load()
        assertTrue(model.state.value.ready && model.state.value.failed)
        assertNull(model.current)
        val warning = assertNotNull(model.state.value.message)
        assertTrue("読み込めません" in warning)
        assertEquals(MappingRevisionResult.Available(revision), model.revision())
        assertTrue(model.state.value.failed && model.state.value.updateAvailable)
        assertEquals(warning, model.state.value.message)
        assertFailsWith<TimetableTimesError.Authentication> { model.download("invalid", revision, network) }
        assertContentEquals(damaged, documents.read("times/saved"))
        assertTrue(model.state.value.failed)
        model.download("synthetic-token", revision, network)
        assertFalse(model.state.value.failed)
        assertEquals(revision, model.current?.revision)
        assertEquals(custom, model.current?.data)
        val reopened = load()
        assertFalse(reopened.state.value.failed)
        assertEquals(model.current, reopened.current)
    }
}
