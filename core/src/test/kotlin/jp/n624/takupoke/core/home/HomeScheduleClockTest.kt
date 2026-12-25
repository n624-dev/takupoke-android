package jp.n624.takupoke.core.home

import java.time.Instant
import jp.n624.takupoke.core.timetable.TimetableBoundaryClock.Interval
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class HomeScheduleClockTest {
    private val start = Instant.parse("2032-04-05T08:59:00+09:00")
    private val lesson = Interval("架空A:0", start.plusSeconds(60), start.plusSeconds(120))

    private fun TestScope.clock() = HomeScheduleClock(backgroundScope) { start.plusMillis(currentTime) }

    private fun TestScope.advanceSeconds(seconds: Long) {
        advanceTimeBy(seconds * 1000 + 2)
        runCurrent()
    }

    @Test
    fun `publishes only starts, ends and the Japanese midnight`() = runTest {
        val clock = clock()
        clock.allow()
        clock.configure(listOf(lesson))
        clock.start()
        advanceSeconds(59)
        assertEquals(0, clock.epoch.value)
        advanceSeconds(1)
        assertEquals(1, clock.epoch.value)
        advanceSeconds(60)
        assertEquals(2, clock.epoch.value)
        advanceSeconds(14 * 3600)
        assertEquals(2, clock.epoch.value)
        advanceSeconds(2 * 3600)
        assertEquals(3, clock.epoch.value)
    }

    @Test
    fun `does nothing before the data may be shown and after it is withdrawn`() = runTest {
        val clock = clock()
        clock.configure(listOf(lesson))
        clock.start()
        advanceSeconds(200)
        assertEquals(0, clock.epoch.value)
        clock.allow()
        clock.start()
        clock.suspend()
        assertFalse(clock.acceptsPlans)
        advanceSeconds(48 * 3600)
        assertEquals(0, clock.epoch.value)
    }

    @Test
    fun `a boundary passed in the background is published on return`() = runTest {
        val clock = clock()
        clock.allow()
        clock.configure(listOf(lesson))
        clock.start()
        clock.pause()
        advanceSeconds(70)
        assertEquals(0, clock.epoch.value)
        clock.start()
        assertEquals(1, clock.epoch.value)
    }
}
