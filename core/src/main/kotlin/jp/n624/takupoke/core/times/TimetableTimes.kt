package jp.n624.takupoke.core.times

import jp.n624.takupoke.core.common.InstantSerializer
import jp.n624.takupoke.core.common.SchoolDate
import jp.n624.takupoke.core.common.iso8601
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.mapping.WireInt
import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.LocalDate

@Serializable
data class TimetableTimes(@Serializable(with = WireInt::class) val schemaVersion: Int, val days: List<Day>) {
    @Serializable
    data class Period(@Serializable(with = WireInt::class) val period: Int, val start: String, val end: String)

    @Serializable
    data class Day(val date: String, val periods: List<Period>)

    fun validated(): TimetableTimes {
        if (schemaVersion != 1 || days.size > 400 || days.distinctBy { it.date }.size != days.size) {
            throw TimetableTimesError.InvalidData()
        }
        for (day in days) {
            if (SchoolDate(iso8601 = day.date) == null || day.periods.size != 8) throw TimetableTimesError.InvalidData()
            var previousEnd = "00:00"
            day.periods.forEachIndexed { index, slot ->
                val valid = slot.period == index + 1 && clock.matches(slot.start) && clock.matches(slot.end) &&
                    slot.start < slot.end && slot.start >= previousEnd
                if (!valid) throw TimetableTimesError.InvalidData()
                previousEnd = slot.end
            }
        }
        return this
    }

    fun time(date: LocalDate, period: Int): String? =
        days.firstOrNull { it.date == date.iso8601 }?.periods?.firstOrNull { it.period == period }
            ?.let { "${it.start}〜${it.end}" }

    private companion object {
        val clock = Regex("(?:[01][0-9]|2[0-3]):[0-5][0-9]")
    }
}

sealed class TimetableTimesError(private val key: String) : Exception() {
    class InvalidData : TimetableTimesError("授業時刻の形式を確認できませんでした。")
    class Unavailable : TimetableTimesError("授業時刻を取得できませんでした。")
    class Storage : TimetableTimesError("授業時刻を保存できませんでした。")
    class Authentication : TimetableTimesError("認証を完了できませんでした。")
    class Changed : TimetableTimesError("取得中に授業時刻が更新されました。もう一度お試しください。")

    override val message: String get() = tr(key)
}

@Serializable
data class SavedTimetableTimes(
    val revision: String,
    @Serializable(with = InstantSerializer::class) val fetchedAt: Instant,
    val data: TimetableTimes,
)
