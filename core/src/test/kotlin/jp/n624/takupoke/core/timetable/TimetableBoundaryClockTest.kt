package jp.n624.takupoke.core.timetable

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TimetableBoundaryClockTest {
    private class Event(val date: Instant, val action: () -> Unit) {
        var cancelled = false
    }

    private val events = mutableListOf<Event>()
    private var now = at("08:59:00")
    private var notifications = 0
    private val clock = TimetableBoundaryClock(
        now = { now },
        schedule = { date, action ->
            val event = Event(date, action)
            events.add(event)
            ScheduledAction { event.cancelled = true }
        },
        changed = { notifications += 1 },
    )

    private fun at(time: String, day: String = "05"): Instant = Instant.parse("2032-04-${day}T$time+09:00")

    private fun interval(id: String, start: String, end: String) = TimetableBoundaryClock.Interval("fictional-$id", at(start), at(end))

    @Test
    fun publishesCardBoundariesAndMidnightOnly() {
        clock.configure(
            listOf(
                interval("A", "09:00:00", "09:35:00"), interval("B", "09:35:00", "09:45:00"), interval("A", "09:45:00", "10:20:00"),
            ),
        )
        clock.start()
        assertEquals(at("09:00:00"), events.last().date)
        assertEquals(0, notifications)
        now = at("09:00:00")
        events.last().action()
        now = at("09:10:00")
        clock.refresh()
        assertEquals(1, notifications)
        assertEquals(at("09:35:00"), events.last().date)
        for ((index, time) in listOf("09:35:00", "09:45:00", "10:20:00").withIndex()) {
            now = at(time)
            events.last().action()
            assertEquals(index + 2, notifications)
        }
        assertEquals(at("00:00:00", "06"), events.last().date)
        now = at("00:00:00", "06")
        events.last().action()
        assertEquals(5, notifications)
        val stale = events.last()
        clock.stop()
        val count = events.size
        assertTrue(stale.cancelled)
        stale.action()
        assertEquals(count, events.size)
        assertEquals(5, notifications)
    }

    @Test
    fun followsTimeJumpsAndChangedPlans() {
        now = at("09:30:00")
        clock.configure(listOf(interval("A", "09:00:00", "10:00:00")))
        clock.start()
        val stale = events.last()
        now = at("08:50:00")
        clock.refresh()
        assertEquals(1, notifications)
        assertEquals(at("09:00:00"), events.last().date)
        now = at("09:50:00")
        clock.refresh()
        now = at("10:10:00")
        clock.configure(listOf(interval("B", "10:05:00", "11:00:00")))
        assertEquals(3, notifications)
        assertEquals(at("11:00:00"), events.last().date)
        stale.action()
        assertEquals(3, notifications)
        clock.clear()
        clock.start()
        assertEquals(at("00:00:00", "06"), events.last().date)
    }

    @Test
    fun configuringDoesNotSwallowABoundary() {
        val values = listOf(interval("A", "09:00:00", "09:35:00"))
        clock.configure(values)
        clock.start()
        for ((offset, expected) in listOf(-1L to 0, 0L to 1, 1L to 1)) {
            now = at("09:00:00").plusMillis(offset)
            clock.configure(values)
            clock.refresh()
            assertEquals(expected, notifications)
        }
        clock.stop()
        now = at("09:35:00")
        clock.configure(values)
        assertEquals(1, notifications, "A hidden screen must not publish")
        clock.start()
        assertEquals(2, notifications)
    }
}
