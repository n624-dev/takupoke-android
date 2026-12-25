package jp.n624.takupoke.core.special

import java.time.Instant
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.special.SpecialScheduleAvailability.State
import jp.n624.takupoke.core.timetable.TimetableDaySchedule.DocumentNotice
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SpecialAvailabilityTest {
    private val now = Instant.parse("2032-04-01T00:00:00Z")

    @Test
    fun homeKeepsLoadedLessonsWhenIndependentStoresAreUnavailable() {
        for (materials in ScheduleLoadState.entries) {
            for (specials in ScheduleLoadState.entries) {
                for (events in ScheduleLoadState.entries) {
                    val value = HomeScheduleAvailability(materials, specials, events)
                    assertEquals(materials == ScheduleLoadState.ready, value.ready)
                    assertEquals(materials == ScheduleLoadState.failed, value.loadFailed)
                }
            }
        }
        assertEquals(ScheduleLoadState.ready, ScheduleLoadState(ready = true, busy = true, failed = true))
        assertEquals(ScheduleLoadState.loading, ScheduleLoadState(ready = false, busy = true, failed = true))
    }

    @Test
    fun loadingFailureAndUnselectedAreDistinctForBothKinds() {
        for (kind in SpecialScheduleKind.entries) {
            for (busy in listOf(false, true)) {
                for (failed in listOf(false, true)) {
                    val value = SpecialScheduleAvailability(false, busy, failed, emptyMap(), emptyMap())
                    assertEquals(if (failed && !busy) State.loadFailed else State.loading, value.state(kind))
                    assertEquals(failed && !busy, value.loadFailed)
                }
            }
            assertEquals(State.unselected, SpecialScheduleAvailability(true, false, false, emptyMap(), emptyMap()).state(kind))
        }
    }

    @Test
    fun firstFailedAnalysisAndPreviousSuccessUseDifferentWarnings() {
        for (kind in SpecialScheduleKind.entries) {
            val name = "fictional.pdf"
            val source = SpecialScheduleSource(kind, name, name, byteCount = 1, digest = "new", acquiredAt = now)
            val analysis = SpecialScheduleAnalysis(
                kind = kind, sourceDigest = "new", sourceName = name, parsedAt = now, schoolYear = 2032,
                coveredDates = listOf("2032-04-05"), coveredClasses = listOf("1_ZZ"),
                periodTimes = emptyMap(), lessons = emptyList(),
            )
            fun state(record: SpecialScheduleRecord?, selected: SpecialScheduleSource = source) = SpecialScheduleAvailability(
                ready = true, busy = false, failed = true, sources = mapOf(kind to selected),
                records = if (record == null) emptyMap() else mapOf(kind to record),
            )
            fun summary(value: SpecialScheduleAvailability, uncovered: Boolean = false) =
                DocumentNotice.special(value, kind)?.weekSummary(kind.title, busy = false, hasUncoveredScope = uncovered)

            assertEquals(State.unanalysed, state(null).state(kind))
            assertFalse("前回" in assertNotNull(state(null).message(kind)))
            val current = SpecialScheduleRecord(kind, name, name, 1, "new", now, analysis)
            assertEquals(State.current, state(current).state(kind))
            assertNull(state(current).message(kind))
            val failed = source.copy(failure = PDFParseError(PDFParseError.Code.unsupported))
            assertEquals(State.current, state(current, failed).state(kind))
            assertEquals(
                "${kind.title}の資料を解析できませんでした。適用できる範囲には保存済みの正常な解析結果を表示しています。",
                state(current, failed).message(kind),
            )
            assertEquals("${kind.title}を解析できません", summary(state(null, failed)))
            assertEquals("${kind.title}は前回の結果を保持", summary(state(current, failed)))
            assertEquals("${kind.title}の一部は未反映", summary(state(current, failed), uncovered = true))
            val previous = current.copy(digest = "old", analysis = analysis.copy(version = analysis.version - 1))
            assertEquals(State.previous, state(previous).state(kind))
            assertTrue("保存済みの正常な解析結果" in assertNotNull(state(previous).message(kind)))
            val orphan = SpecialScheduleAvailability(true, false, false, emptyMap(), mapOf(kind to previous))
            assertEquals(State.previous, orphan.state(kind))
        }
    }
}
