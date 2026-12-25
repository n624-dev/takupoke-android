package jp.n624.takupoke.core.timetable

import java.time.LocalDate
import kotlin.math.ceil
import kotlin.math.min
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WeekNavigationTest {
    private val weeks = (0L..5L).map { LocalDate.of(2026, 11, 2).plusWeeks(it) }

    @Test
    fun badgeStaysCenteredAndInsideTheVisibleArea() {
        assertEquals(240.0, WeekEdgePull.badgeCenter(WeekRect(0.0, 0.0, 340.0, 420.0), 60.0))
        assertEquals(440.0, WeekEdgePull.badgeCenter(WeekRect(0.0, 240.0, 340.0, 400.0), 60.0))
        assertEquals(20.0, WeekEdgePull.badgeCenter(WeekRect(0.0, 0.0, 300.0, 40.0), 55.0))
        for (visible in listOf(WeekRect(0.0, 0.0, 340.0, 128.0), WeekRect(0.0, 250.0, 340.0, 380.0))) {
            for (previous in listOf(false, true)) {
                for (preferredY in listOf(visible.minY, visible.midY, visible.maxY)) {
                    val frame = WeekEdgePull.badgeFrame(visible, preferredY, WeekSize(118.0, 68.0), previous, 10.0)
                    assertTrue(frame.minX >= visible.minX + 10 && frame.maxX <= visible.maxX - 10)
                    assertTrue(frame.minY >= visible.minY + 10 && frame.maxY <= visible.maxY - 10)
                    assertEquals(10.0, if (previous) frame.minX - visible.minX else visible.maxX - frame.maxX)
                }
            }
        }
    }

    @Test
    fun handoffKeepsTheReleasedContentPosition() {
        assertEquals(-298.0, WeekEdgePull.incomingOffset(340.0, -42.0, 90.0, -7))
        assertEquals(309.0, WeekEdgePull.incomingOffset(340.0, 121.0, 90.0, 7))
        assertEquals(340.0, WeekEdgePull.incomingOffset(340.0, 0.0, 0.0, 7))
        for (range in listOf(0.0, 90.0, 500.0)) {
            for (offset in listOf(-42.0, 0.0, range / 2, range, range + 31)) {
                val edge = offset + WeekEdgePull.rubberBandOffset(offset, range)
                assertEquals(offset.coerceIn(0.0, range), edge, 0.001)
            }
        }
    }

    @Test
    fun pullConsumesHiddenColumnsAndUsesTheFinalFingerPosition() {
        val horizontal = WeekPoint(250.0, 3.0)
        val narrow = assertNotNull(WeekEdgePull.of(horizontal, 0.0, 0.0))
        val wide = assertNotNull(WeekEdgePull.of(horizontal, 70.0, 260.0))
        assertNull(WeekEdgePull.of(WeekPoint(3.0, 80.0), 0.0, 0.0))
        assertEquals(0.0, narrow.distance(WeekPoint(120.0, 150.0)), 0.0001)
        for ((x, expected) in listOf(-190.0 to 0.0, 70.0 to 0.0, -305.0 to -115.0, 185.0 to 115.0)) {
            assertEquals(expected, wide.distance(WeekPoint(x, 2.0)), 0.0001)
        }
        fun release(x: Double, previous: Boolean = true, next: Boolean = true) =
            WeekEdgePull.weekOffset(narrow.distance(WeekPoint(x, 0.0)), previous, next)
        assertEquals(listOf(0, -7, 0, 7, 0), listOf(35.0, 130.0, 70.0, -130.0, -70.0).map { release(it) })
        assertEquals(0, release(350.0, previous = false))
        assertEquals(0, release(-350.0, next = false))
    }

    @Test
    fun preparedWeeksIncludeTheWeekBeyondArrival() {
        val bounds = weeks[0]..weeks[5]
        fun prepared(selected: Int, arriving: Int?) =
            WeekEdgePull.preparedWeeks(weeks[selected], arriving?.let { weeks[it] }, bounds).map { weeks.indexOf(it) }
        assertEquals(listOf(1, 2, 3), prepared(2, null))
        assertEquals(listOf(1, 2, 3), prepared(2, 5))
        assertEquals(listOf(1, 2, 3, 4), prepared(2, 3))
        assertEquals(listOf(1, 2, 3, 4), prepared(3, 2))
        assertEquals(listOf(0, 1, 2), prepared(1, 0))
        assertEquals(listOf(3, 4, 5), prepared(4, 5))
    }

    @Test
    fun eachPullWaitsForItsOwnReadyPageAndCommitsOnce() {
        val bounds = weeks[0]..weeks[4]
        val releases = WeekPullReleases()
        releases.append(weeks[0], 125.0, bounds)
        releases.append(weeks[0], -114.0, bounds)
        assertTrue(releases.isEmpty)
        for ((source, distance) in listOf(0 to -125.0, 0 to -180.0, 1 to -125.0, 2 to -125.0, 3 to 125.0)) {
            releases.append(weeks[source], distance, bounds)
        }
        assertEquals(weeks[2], releases.lastDestination)
        assertEquals(weeks.subList(1, 4), weeks.filter(releases::containsDestination))
        assertNull(releases.consume(weeks[0]) { it == weeks[0] })
        assertNull(releases.consume(weeks[1]) { true })
        for ((source, target) in listOf(0 to 1, 1 to 2, 2 to 3, 3 to 2)) {
            assertEquals(WeekPullReleases.Move(weeks[source], weeks[target]), releases.consume(weeks[source]) { true })
            assertEquals(source != 3, releases.containsDestination(weeks[2]))
        }
        assertNull(releases.consume(weeks[2]) { true })
        releases.append(weeks[2], 125.0, bounds)
        releases.cancel()
        assertNull(releases.consume(weeks[2]) { true })
    }

    @Test
    fun earlyContactsKeepTheirDisplacements() {
        val (current, upcoming) = weeks
        val contacts = WeekDeferredPulls()
        contacts.append(WeekDeferredPulls.Contact(current, null, WeekPoint(-160.0, 4.0)))
        contacts.append(WeekDeferredPulls.Contact(null, null, WeekPoint(160.0, 0.0)))
        assertNull(contacts.consume(upcoming) { WeekHorizontalPosition(0.0, 0.0) })
        assertNull(contacts.consume(current) { null })
        val first = assertNotNull(contacts.consume(current) { WeekHorizontalPosition(0.0, 40.0) })
        assertEquals(40.0, first.start.offset(first.translation))
        assertEquals(-120.0, first.start.pullDistance(first.translation))
        // The second contact uses the hidden columns of the arriving week.
        val second = assertNotNull(contacts.consume(upcoming) { WeekHorizontalPosition(55.0, 120.0) })
        assertEquals(0.0, second.start.offset(second.translation))
        assertEquals(105.0, second.start.pullDistance(second.translation))
        assertTrue(contacts.isEmpty)
        contacts.append(WeekDeferredPulls.Contact(upcoming, WeekHorizontalPosition(4.0, 20.0), WeekPoint(-160.0, 1.0)))
        val measured = assertNotNull(contacts.consume(upcoming) { null })
        assertEquals(-144.0, measured.start.pullDistance(measured.translation))
    }

    @Test
    fun slideClockKeepsItsDurationAndLimitsCatchUp() {
        val duration = 0.25
        for (rate in listOf(30.0, 60.0, 120.0)) {
            val clock = WeekSlideClock()
            for (frame in 1..ceil(duration * rate).toInt()) {
                val target = frame / rate
                assertEquals(min(1.0, target / duration), clock.progress((frame - 1) / rate, target, duration), 0.000001)
            }
        }
        val delayed = WeekSlideClock()
        val first = delayed.progress(0.0, 1.0 / 60, duration)
        val afterStall = delayed.progress(0.1, 7.0 / 60, duration)
        val next = delayed.progress(7.0 / 60, 8.0 / 60, duration)
        assertEquals((1.0 / 30) / duration, afterStall - first, 0.000001)
        assertEquals((1.0 / 60) / duration, next - afterStall, 0.000001)
        assertFalse(first == afterStall)
    }
}
