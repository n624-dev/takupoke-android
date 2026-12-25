package jp.n624.takupoke.core.common

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlinx.serialization.Serializable

val japanZone: ZoneId = ZoneId.of("Asia/Tokyo")

/**
 * Constructors and constants of the iOS `SchoolDate`. The type itself is [LocalDate]:
 * `SchoolDate(iso8601 = "2033-04-01")` and `SchoolDate(2033, 4, 1)` return null for an invalid day.
 */
object SchoolDate {
    private val isoPattern = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")

    operator fun invoke(iso8601: String): LocalDate? {
        if (!isoPattern.matches(iso8601)) return null
        val (year, month, day) = iso8601.split('-').map(String::toInt)
        return invoke(year, month, day)
    }

    operator fun invoke(year: Int, month: Int, day: Int): LocalDate? {
        if (year !in 1..9999 || month !in 1..12 || day < 1) return null
        val first = LocalDate.of(year, month, 1)
        return if (day <= first.lengthOfMonth()) first.withDayOfMonth(day) else null
    }

    fun today(zone: ZoneId = japanZone): LocalDate = LocalDate.now(zone)
}

/** The day in Japan at this instant. */
val Instant.schoolDate: LocalDate get() = atZone(japanZone).toLocalDate()

/** Always `yyyy-MM-dd`. */
val LocalDate.iso8601: String get() = toString()

/** Japanese school years run from April 1 through the following March 31. */
val LocalDate.schoolYear: Int get() = if (monthValue >= 4) year else year - 1

fun LocalDate.dateInJapan(hour: Int = 0, minute: Int = 0): Instant? {
    if (hour !in 0..23 || minute !in 0..59) return null
    return atTime(LocalTime.of(hour, minute)).atZone(japanZone).toInstant()
}

/** Whole days from this day until [other]; negative when [other] is earlier. */
fun LocalDate.daysUntil(other: LocalDate): Int = ChronoUnit.DAYS.between(this, other).toInt()

fun LocalDate.addingDays(count: Int): LocalDate = plusDays(count.toLong())

/** The same day in the previous month, or its last day. */
fun LocalDate.previousMonth(): LocalDate? = if (year > 1 || monthValue > 1) minusMonths(1) else null

/** Monday is 1; Sunday is 7. */
val LocalDate.schoolWeekday: Int get() = dayOfWeek.value

val LocalDate.monday: LocalDate get() = addingDays(1 - schoolWeekday)

/** The timetable opens the following week on Saturday and Sunday. */
val LocalDate.displayWeekStart: LocalDate get() = if (schoolWeekday >= 6) addingDays(8 - schoolWeekday) else monday

/** The end boundary is exclusive. */
@Serializable
data class SchoolDateRange(
    @Serializable(LocalDateSerializer::class) val start: LocalDate,
    @Serializable(LocalDateSerializer::class) val endExclusive: LocalDate,
) {
    init {
        require(start < endExclusive) { "Empty date range" }
    }

    operator fun contains(date: LocalDate): Boolean = start <= date && date < endExclusive

    fun overlaps(other: SchoolDateRange): Boolean = start < other.endExclusive && other.start < endExclusive

    companion object {
        /** The iOS failable initializer. */
        fun orNull(start: LocalDate, endExclusive: LocalDate): SchoolDateRange? =
            if (start < endExclusive) SchoolDateRange(start, endExclusive) else null
    }
}
