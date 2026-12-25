package jp.n624.takupoke.core.common

import java.time.Instant
import java.time.LocalDate
import kotlinx.serialization.Serializable

/** Retention uses Japan time and the actual date, never the timetable's selected week. */
@Serializable
data class SchoolDataPeriod(val schoolYear: Int, val half: Int) {
    constructor(day: LocalDate) : this(day.schoolYear, if (day.monthValue in 4..9) 1 else 2)

    val endsAt: Instant?
        get() = (if (half == 1) SchoolDate(schoolYear, 10, 1) else SchoolDate(schoolYear + 1, 4, 1))?.dateInJapan()

    companion object {
        fun current(at: Instant = Instant.now()): SchoolDataPeriod = SchoolDataPeriod(at.schoolDate)
    }
}
