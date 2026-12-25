package jp.n624.takupoke.core.timetable

import java.time.LocalDate
import java.util.UUID

/** Lives as long as the application, independent of busy and error updates. Use it from the main thread. */
class TimetableProjectionCache(private var suspended: Boolean = false) {
    data class Key(val materials: UUID, val specials: UUID, val events: UUID)

    data class ClockKey(
        val period: Int,
        val days: List<LocalDate>,
        val classes: List<String>,
        val includesChanges: Boolean,
        val international: Boolean,
        val mappingRevision: String,
        val timesRevision: String,
    )

    data class WeekBoundsKey(val anchor: LocalDate, val classes: List<String>, val includesChanges: Boolean)

    private var stored: Pair<Key, TimetableSchedule.SourceIndex>? = null
    private val clocks = TimetableBoundedMemo<ClockKey, String?>(512)
    private val weekBounds = TimetableBoundedMemo<WeekBoundsKey, ClosedRange<LocalDate>>(8)
    private val empty = TimetableSchedule.SourceIndex(timetable = null, changes = null, events = null, specials = emptyList())

    fun sourceIndex(key: Key, make: () -> TimetableSchedule.SourceIndex): TimetableSchedule.SourceIndex {
        if (suspended) return empty
        stored?.let { if (it.first == key) return it.second }
        val value = make()
        clocks.removeAll()
        weekBounds.removeAll()
        stored = key to value
        return value
    }

    fun periodTime(key: ClockKey, index: TimetableSchedule.SourceIndex, make: () -> String?): String? {
        if (suspended || stored?.second !== index) return null
        return clocks.value(key, make)
    }

    fun reachableWeeks(
        key: WeekBoundsKey,
        index: TimetableSchedule.SourceIndex,
        make: () -> ClosedRange<LocalDate>,
    ): ClosedRange<LocalDate> {
        if (suspended || stored?.second !== index) return make()
        return weekBounds.value(key, make)
    }

    fun suspend() {
        stored = null
        clocks.removeAll()
        weekBounds.removeAll()
        suspended = true
    }

    fun resume() {
        suspended = false
    }
}
