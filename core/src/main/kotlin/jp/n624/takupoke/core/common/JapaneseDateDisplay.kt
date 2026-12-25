package jp.n624.takupoke.core.common

import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import jp.n624.takupoke.core.l10n.AppLanguage
import jp.n624.takupoke.core.l10n.L10n
import jp.n624.takupoke.core.l10n.tr
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * School dates are Gregorian dates in Japan. They are shown in the app's language;
 * in English the user's region decides the order.
 */
@Suppress("UNUSED_PARAMETER", "DEPRECATION")
object JapaneseDateDisplay {
    /** The device region, set by the app at start. */
    @Volatile var region: String? = null

    /** English date pattern for a skeleton such as `yMMMd`. The app replaces it with the platform's data. */
    @Volatile var englishPattern: (skeleton: String, locale: Locale) -> String = ::defaultEnglishPattern

    val locale: Locale get() = locale(L10n.language.tag, region)

    fun locale(preferredLocalization: String?, region: String?): Locale =
        if (preferredLocalization == AppLanguage.ENGLISH.tag) Locale("en", region ?: "US") else Locale("ja", region ?: "JP")

    fun isEnglish(locale: Locale): Boolean = locale.language == "en"

    /** 日時 in Japan with the 24-hour clock: 「2026年12月1日 21:34」. */
    fun dateTime(value: Instant, seconds: Boolean = false, locale: Locale = this.locale): String =
        full(value.schoolDate, locale) + (if (isEnglish(locale)) " at " else " ") + time(value, seconds, locale)

    /**
     * A saved 「2032/04/02 08:05」 or 「2032/04/02」 (already in Japan time) in the common format.
     * Any other text is shown as written.
     */
    fun savedTimestamp(value: String, locale: Locale = this.locale): String {
        val day = SchoolDate(iso8601 = value.take(10).replace('/', '-')) ?: return value
        val rest = value.drop(10).trim()
        if (rest.isEmpty()) return full(day, locale)
        val clock = rest.split(':')
        if (clock.size !in 2..3 || clock.any { it.length != 2 }) return value
        val numbers = clock.map { it.toIntOrNull() ?: return value }
        if (numbers[0] !in 0..23 || numbers.drop(1).any { it !in 0..59 }) return value
        val instant = day.dateInJapan(numbers[0], numbers[1]) ?: return value
        return dateTime(instant.plusSeconds(numbers.getOrElse(2) { 0 }.toLong()), numbers.size == 3, locale)
    }

    /** 時刻「08:50」, 24-hour in every language. */
    fun time(value: Instant, seconds: Boolean = false, locale: Locale = this.locale): String {
        val time = value.atZone(japanZone)
        val minutes = clock(time.hour, time.minute, locale)
        return if (seconds) minutes + ":%02d".format(Locale.ROOT, time.second) else minutes
    }

    /** 「08:50〜09:35」 from the saved 「H:MM」 texts; anything else is shown as written. */
    fun timeRange(start: String, end: String, locale: Locale = this.locale): String {
        fun padded(value: String): String {
            val parts = value.split(':')
            if (parts.size != 2 || parts[1].length != 2) return value
            val hour = parts[0].toIntOrNull()?.takeIf { it in 0..23 } ?: return value
            val minute = parts[1].toIntOrNull()?.takeIf { it in 0..59 } ?: return value
            return clock(hour, minute, locale)
        }
        return padded(start) + rangeMark(locale) + padded(end)
    }

    /** 「12/1」. */
    fun numeric(day: LocalDate, locale: Locale = this.locale): String =
        if (isEnglish(locale)) english(day, "Md", locale) else "${day.monthValue}/${day.dayOfMonth}"

    /** 月日「12月1日」. */
    fun monthDay(day: LocalDate, locale: Locale = this.locale): String =
        if (isEnglish(locale)) english(day, "MMMd", locale) else "${day.monthValue}月${day.dayOfMonth}日"

    fun monthDayWithWeekday(day: LocalDate, locale: Locale = this.locale): String =
        if (isEnglish(locale)) english(day, "MMMEd", locale) else "${monthDay(day, locale)}（${weekday(day, locale)}）"

    /** 「12/22（火）」 for narrow columns, in English "Tue 12/22". */
    fun numericWithWeekday(day: LocalDate, locale: Locale = this.locale): String =
        if (isEnglish(locale)) "${weekday(day, locale)} ${numeric(day, locale)}"
        else "${numeric(day, locale)}（${weekday(day, locale)}）"

    /** 日付「2026年12月1日」, in English the region's order. */
    fun full(day: LocalDate, locale: Locale = this.locale): String =
        if (isEnglish(locale)) english(day, "yMMMd", locale) else "${day.year}年${day.monthValue}月${day.dayOfMonth}日"

    /** A saved date text for the screen. A text that is not a date is shown as written. */
    fun full(iso8601: String, locale: Locale = this.locale): String =
        SchoolDate(iso8601 = iso8601)?.let { full(it, locale) } ?: iso8601

    /** 曜日付き日付「2026年12月1日（火）」. */
    fun fullWithWeekday(day: LocalDate, locale: Locale = this.locale): String =
        if (isEnglish(locale)) english(day, "yMMMEd", locale) else "${full(day, locale)}（${weekday(day, locale)}）"

    /** 期間: 「2026年12月1日〜4日」, 「2026年11月30日〜12月4日」, 「2026年12月28日〜2027年1月5日」. */
    fun period(start: LocalDate, end: LocalDate, locale: Locale = this.locale): String {
        if (start == end) return full(start, locale)
        if (isEnglish(locale)) return full(start, locale) + " – " + full(end, locale)
        val last = when {
            start.year != end.year -> full(end, locale)
            start.month != end.month -> monthDay(end, locale)
            else -> "${end.dayOfMonth}日"
        }
        return full(start, locale) + "〜" + last
    }

    /** A period from saved date texts; one day when both ends are the same. */
    fun period(iso8601: String, end: String, locale: Locale = this.locale): String {
        val first = SchoolDate(iso8601 = iso8601)
        val last = SchoolDate(iso8601 = end)
        if (first != null && last != null) return period(first, last, locale)
        val start = full(iso8601, locale)
        return if (iso8601 == end) start else start + (if (isEnglish(locale)) " – " else "〜") + full(end, locale)
    }

    /** A coming period without its years where the month and day are enough. */
    fun nearPeriod(iso8601: String, end: String, today: LocalDate, locale: Locale = this.locale): String {
        val first = SchoolDate(iso8601 = iso8601)
        val last = SchoolDate(iso8601 = end)
        if (first == null || last == null || first > last || abs(today.daysUntil(first)) >= 335 ||
            abs(today.daysUntil(last)) >= 335 || first.daysUntil(last) >= 335
        ) return period(iso8601, end, locale)
        if (first == last) return monthDay(first, locale)
        if (isEnglish(locale)) return monthDay(first, locale) + " – " + monthDay(last, locale)
        return monthDay(first, locale) + "〜" + if (first.month == last.month) "${last.dayOfMonth}日" else monthDay(last, locale)
    }

    /** 学校年度「2026年度」. */
    fun schoolYear(year: Int): String = tr("%@年度", year.toString())

    fun weekday(day: LocalDate, locale: Locale = this.locale): String =
        if (isEnglish(locale)) formatted(day, "EEE") else "月火水木金土日"[day.schoolWeekday - 1].toString()

    fun fullWeekday(day: LocalDate, locale: Locale = this.locale): String =
        if (isEnglish(locale)) formatted(day, "EEEE") else weekday(day, locale) + "曜日"

    fun dayNumber(day: LocalDate, locale: Locale = this.locale): String = day.dayOfMonth.toString()

    fun weekRange(start: LocalDate, ending: LocalDate, compact: Boolean, locale: Locale = this.locale): String {
        val words = isEnglish(locale) && !compact
        val first = if (words) monthDay(start, locale) else numeric(start, locale)
        val last = when {
            compact && start.year == ending.year && start.month == ending.month -> dayNumber(ending, locale)
            words -> monthDay(ending, locale)
            else -> numeric(ending, locale)
        }
        return first + rangeMark(locale) + last
    }

    fun dateList(days: List<LocalDate>, locale: Locale = this.locale): String =
        days.joinToString(if (isEnglish(locale)) ", " else "、") { monthDay(it, locale) }

    fun clock(hour: Int, minute: Int, locale: Locale = this.locale): String =
        if (hour in 0..23 && minute in 0..59) "%02d:%02d".format(Locale.ROOT, hour, minute) else ""

    /** Elapsed time without zero units: 「1時間11分47秒」, in English "1h 11m 47s". */
    fun duration(seconds: Double, locale: Locale = this.locale): String {
        val total = maxOf(0L, seconds.roundToLong())
        val english = isEnglish(locale)
        val parts = listOf(
            Triple(total / 86_400, "日", "d"),
            Triple(total % 86_400 / 3_600, "時間", "h"),
            Triple(total % 3_600 / 60, "分", "m"),
            Triple(total % 60, "秒", "s"),
        ).filter { it.first > 0 }
        if (parts.isEmpty()) return if (english) "0s" else "0秒"
        return parts.joinToString(if (english) " " else "") { "${it.first}${if (english) it.third else it.second}" }
    }

    private fun rangeMark(locale: Locale) = if (isEnglish(locale)) "–" else "〜"

    private fun english(day: LocalDate, skeleton: String, locale: Locale) = formatted(day, englishPattern(skeleton, locale))

    private fun formatted(day: LocalDate, pattern: String): String =
        DateTimeFormatter.ofPattern(pattern, Locale.US).format(day)
}

private fun defaultEnglishPattern(skeleton: String, locale: Locale): String {
    val monthFirst = locale.country in setOf("US", "CA", "PH", "JP", "")
    return when (skeleton) {
        "Md" -> if (monthFirst) "M/d" else "dd/MM"
        "MMMd" -> if (monthFirst) "MMM d" else "d MMM"
        "MMMEd" -> if (monthFirst) "EEE, MMM d" else "EEE, d MMM"
        "yMMMd" -> if (monthFirst) "MMM d, y" else "d MMM y"
        "yMMMEd" -> if (monthFirst) "EEE, MMM d, y" else "EEE, d MMM y"
        else -> error("Unknown date skeleton: $skeleton")
    }
}
