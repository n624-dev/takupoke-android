package jp.n624.takupoke.core.timetable

import java.time.Instant
import java.time.LocalDate
import jp.n624.takupoke.core.common.japanZone
import jp.n624.takupoke.core.common.schoolDate

/** Cancels a scheduled action; harmless after the action has run. */
fun interface ScheduledAction {
    fun cancel()
}

/**
 * Publishes only a changed school date or set of active cards. The screen reads [currentDate] on other redraws
 * instead of keeping the last tick. Use it from one thread (the main thread on Android).
 */
class TimetableBoundaryClock(
    private val now: () -> Instant,
    private val schedule: (Instant, () -> Unit) -> ScheduledAction,
    private val changed: () -> Unit,
) {
    data class Interval(val id: String, val start: Instant, val end: Instant)

    private data class Signature(val day: LocalDate, val active: Set<String>)

    private var intervals = emptyList<Interval>()
    private var signature: Signature? = null
    private var pendingChange = false
    private var cancellation: ScheduledAction? = null
    private var generation = 0L
    private var running = false

    val currentDate: Instant get() = now()

    fun configure(values: List<Interval>) {
        val date = now()
        // Compare the passage of time with the previous plan before replacing it.
        // A redraw alone does not prove that the screen read the time after a boundary.
        if (signature != null && signature != snapshot(date)) pendingChange = true
        intervals = values.filter { it.start < it.end }
        signature = snapshot(date)
        if (running && pendingChange) {
            pendingChange = false
            changed()
        }
        reschedule(date)
    }

    fun start() {
        running = true
        refresh()
    }

    fun stop() {
        running = false
        cancelSchedule()
    }

    fun clear() {
        stop()
        intervals = emptyList()
        signature = null
        pendingChange = false
    }

    fun refresh() {
        if (!running) return
        val date = now()
        val current = snapshot(date)
        val differs = signature != null && signature != current
        signature = current
        if (differs || pendingChange) {
            pendingChange = false
            changed()
        }
        reschedule(date)
    }

    private fun snapshot(date: Instant) = Signature(
        date.schoolDate,
        intervals.filter { it.start <= date && date < it.end }.mapTo(mutableSetOf()) { it.id },
    )

    private fun cancelSchedule() {
        generation += 1
        cancellation?.cancel()
        cancellation = null
    }

    private fun reschedule(date: Instant) {
        cancelSchedule()
        if (!running) return
        val midnight = date.schoolDate.plusDays(1).atStartOfDay(japanZone).toInstant()
        val next = intervals.flatMap { listOf(it.start, it.end) }.filter { date < it }.plus(midnight).min()
        val token = generation
        cancellation = schedule(next) {
            if (running && generation == token) {
                cancellation = null
                refresh()
            }
        }
    }
}
