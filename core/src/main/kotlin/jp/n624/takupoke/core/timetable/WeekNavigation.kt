package jp.n624.takupoke.core.timetable

import java.time.LocalDate
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** A point or a movement, in the caller's unit (dp on Android). */
data class WeekPoint(val x: Double, val y: Double)

data class WeekSize(val width: Double, val height: Double)

data class WeekRect(val x: Double, val y: Double, val width: Double, val height: Double) {
    val minX: Double get() = x
    val minY: Double get() = y
    val maxX: Double get() = x + width
    val maxY: Double get() = y + height
    val midY: Double get() = y + height / 2
}

/** Advances with the display's elapsed time without catching up in one frame after a missed one. */
class WeekSlideClock {
    private var lastTarget: Double? = null
    private var elapsed = 0.0

    /** All values are seconds. */
    fun progress(timestamp: Double, target: Double, duration: Double): Double {
        val previous = lastTarget ?: timestamp
        if (target > previous) {
            elapsed += min(target - previous, 1.0 / 30)
            lastTarget = target
        }
        return min(1.0, elapsed / duration)
    }
}

/**
 * Distances are measured from the finger's starting position. A wide week uses up its remaining horizontal
 * scroll range before either edge can arm.
 */
class WeekEdgePull private constructor(private val left: Double, private val right: Double) {
    fun distance(translation: WeekPoint): Double {
        if (abs(translation.x) <= abs(translation.y)) return 0.0
        return max(0.0, translation.x - left) + min(0.0, translation.x + right)
    }

    companion object {
        const val threshold = 115.0

        /** Null for a movement that is not mainly horizontal. */
        fun of(velocity: WeekPoint, offset: Double, scrollRange: Double): WeekEdgePull? {
            if (abs(velocity.x) <= abs(velocity.y)) return null
            val range = max(0.0, scrollRange)
            val left = min(range, max(0.0, offset))
            return WeekEdgePull(left, range - left)
        }

        fun weekOffset(distance: Double, previous: Boolean, next: Boolean): Int = when {
            previous && distance >= threshold -> -7
            next && distance <= -threshold -> 7
            else -> 0
        }

        fun preparedWeeks(selected: LocalDate, arriving: LocalDate?, bounds: ClosedRange<LocalDate>): List<LocalDate> {
            val offsets = mutableListOf(-7L, 0L, 7L)
            if (arriving == selected.plusDays(-7)) offsets.add(0, -14)
            if (arriving == selected.plusDays(7)) offsets.add(14)
            return offsets.map(selected::plusDays).filter { it in bounds }
        }

        fun rubberBandOffset(offset: Double, scrollRange: Double): Double =
            min(max(0.0, offset), max(0.0, scrollRange)) - offset

        /** Keeps [margin] free on both axes. The caller chooses a compact badge for a short visible body. */
        fun badgeFrame(visible: WeekRect, preferredY: Double, size: WeekSize, previous: Boolean, margin: Double): WeekRect {
            val minY = visible.minY + margin
            val x = if (previous) visible.minX + margin else visible.maxX - margin - size.width
            val y = min(max(minY, preferredY - size.height / 2), max(minY, visible.maxY - margin - size.height))
            return WeekRect(x, y, size.width, size.height)
        }

        /** Coordinates are local to the grid, after clipping to the visible body. */
        fun badgeCenter(visible: WeekRect, headerHeight: Double): Double {
            val firstCell = min(visible.maxY, max(visible.minY, headerHeight))
            return if (firstCell < visible.maxY) (firstCell + visible.maxY) / 2 else visible.midY
        }

        /** Where the next page starts when the visible gap is smaller than the finger's travel. */
        fun incomingOffset(viewportWidth: Double, offset: Double, scrollRange: Double, days: Int): Double {
            val clamped = min(max(0.0, offset), max(0.0, scrollRange))
            val direction = if (days > 0) 1.0 else -1.0
            val exposed = min(viewportWidth, max(0.0, (offset - clamped) * direction))
            return direction * (viewportWidth - exposed)
        }
    }
}

/**
 * Releases are ordered by the week each contact started from. A release stays pending while its exact
 * destination finishes preparing.
 */
class WeekPullReleases {
    data class Move(val source: LocalDate, val destination: LocalDate)

    private val pending = ArrayDeque<Move>()
    val isEmpty: Boolean get() = pending.isEmpty()
    val lastDestination: LocalDate? get() = pending.lastOrNull()?.destination

    fun containsDestination(week: LocalDate): Boolean = pending.any { it.destination == week }

    fun append(source: LocalDate, distance: Double, bounds: ClosedRange<LocalDate>) {
        if ((lastDestination ?: source) != source || source !in bounds) return
        val previous = source.plusDays(-7)
        val next = source.plusDays(7)
        val days = WeekEdgePull.weekOffset(distance, previous = previous in bounds, next = next in bounds)
        if (days != 0) pending.addLast(Move(source, if (days > 0) next else previous))
    }

    fun consume(source: LocalDate, isReady: (LocalDate) -> Boolean): Move? {
        val first = pending.firstOrNull() ?: return null
        if (first.source != source || !isReady(source) || !isReady(first.destination)) return null
        return pending.removeFirst()
    }

    fun cancel() = pending.clear()
}

class WeekHorizontalPosition(offset: Double, range: Double) {
    val range: Double = max(0.0, range)
    val offset: Double = min(this.range, max(0.0, offset))

    fun offset(translation: WeekPoint): Double = min(range, max(0.0, offset - translation.x))

    fun pullDistance(translation: WeekPoint): Double =
        WeekEdgePull.of(WeekPoint(1.0, 0.0), offset, range)?.distance(translation) ?: 0.0
}

class WeekDeferredPulls {
    data class Contact(val week: LocalDate?, val start: WeekHorizontalPosition?, val translation: WeekPoint)

    data class Pull(val start: WeekHorizontalPosition, val translation: WeekPoint)

    private val contacts = ArrayDeque<Contact>()
    val isEmpty: Boolean get() = contacts.isEmpty()

    fun append(contact: Contact) = contacts.addLast(contact)

    fun consume(week: LocalDate, startingPosition: () -> WeekHorizontalPosition?): Pull? {
        val first = contacts.firstOrNull() ?: return null
        if (first.week != null && first.week != week) return null
        val start = first.start ?: startingPosition() ?: return null
        contacts.removeFirst()
        return Pull(start, first.translation)
    }

    fun cancel() = contacts.clear()
}
