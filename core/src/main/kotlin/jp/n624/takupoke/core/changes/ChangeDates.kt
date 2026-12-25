package jp.n624.takupoke.core.changes

import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.floor
import kotlin.math.min
import jp.n624.takupoke.core.changes.ChangeParseError.Code
import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.common.SchoolDate
import jp.n624.takupoke.core.common.japanZone
import kotlinx.serialization.Serializable

private const val DAYS_FROM_1900_TO_1904 = 1462
private const val WEEKDAYS = "月火水木金土日"

/** Excel's first system counts a 29 February 1900 that never existed, so that serial is refused. */
fun ChangeNormalizer.serialDate(value: String): String {
    if (!isSerial(value)) return value
    val days = value.toDouble()
    if (days <= 0 || days >= 2_958_466 || days.toInt() == 60) throw ChangeParseError(Code.date)
    val date = LocalDate.of(1899, 12, 30).plusDays(days.toLong() + if (days < 60) 1 else 0)
    return "${date.year}/${date.monthValue}/${date.dayOfMonth}"
}

internal fun shiftedFrom1904(serial: Double): String = (serial + DAYS_FROM_1900_TO_1904).toString()

/** 「YYYY-MM-DD」. A date without a year belongs to the given school year. */
fun ChangeNormalizer.date(value: String, defaultYear: Int?): String {
    var text = serialDate(text(value))
    for (separator in listOf("年", "月", ".", "-")) text = text.replace(separator, "/")
    text = replace(text.replace("日", ""), "\\s+", "")
    val numbers = text.split("/").map { it.asciiInt() ?: throw ChangeParseError(Code.date) }
    val (year, month, day) = when {
        matches(text, "^[0-9]{4}/[0-9]{1,2}/[0-9]{1,2}$") -> numbers
        matches(text, "^[0-9]{1,2}/[0-9]{1,2}$") && defaultYear != null ->
            listOf(if (numbers[0] <= 3) defaultYear + 1 else defaultYear) + numbers
        else -> throw ChangeParseError(Code.date)
    }
    if (year !in 1900..9999) throw ChangeParseError(Code.date)
    return try {
        LocalDate.of(year, month, day).toString()
    } catch (_: DateTimeException) {
        throw ChangeParseError(Code.date)
    }
}

private fun weekdayForms(day: String) = listOf(day, day + "曜", day + "曜日", "($day)")

fun ChangeNormalizer.knownWeekday(value: String): Boolean {
    val shown = text(value)
    return WEEKDAYS.any { shown in weekdayForms(it.toString()) }
}

fun ChangeNormalizer.weekday(normalizedDate: String): String? =
    SchoolDate(iso8601 = normalizedDate)?.let { WEEKDAYS[it.dayOfWeek.value - 1].toString() }

fun ChangeNormalizer.weekdayMatches(value: String, normalizedDate: String): Boolean =
    weekday(normalizedDate)?.let { text(value) in weekdayForms(it) } == true

fun ChangeNormalizer.readableDate(
    value: String,
    defaultYear: Int?,
    uses1904: Boolean = false,
    displayLocale: Locale? = null,
): String? {
    val input = text(value)
    val day = try {
        SchoolDate(iso8601 = date(if (uses1904 && isSerial(input)) shiftedFrom1904(input.toDouble()) else input, defaultYear))
    } catch (_: ChangeParseError) {
        null
    }
    return day?.let { JapaneseDateDisplay.full(it, displayLocale ?: Locale.JAPAN) }
}

data class ChangeReason(val reason: String?, val remaining: String?)

private val reasonLabel = Regex("^\\s*(変更理由|理由)\\s*[:：]\\s*(?=\\S)")

/** Lines such as 「理由：…」 in the note. A separate reason column wins and hides only its own repetition. */
fun ChangeNormalizer.reason(dedicated: String, note: String): ChangeReason {
    fun reasonIn(line: String): String? = reasonLabel.find(line)?.let { line.substring(it.range.last + 1) }
    val lines = note.split("\n")
    if (dedicated.isNotEmpty()) {
        val retained = lines.filter { reasonIn(it) != dedicated }.joinToString("\n")
        return ChangeReason(dedicated, retained.takeIf { it != note })
    }
    val reasons = lines.mapNotNull(::reasonIn)
    if (reasons.isEmpty()) return ChangeReason(null, null)
    return ChangeReason(reasons.joinToString("\n"), lines.filter { reasonIn(it) == null }.joinToString("\n").trimSpaces())
}

/** An update time from the workbook, shown in Japan time. */
@Serializable
data class ChangeTimestamp(val display: String, val hasTime: Boolean) {
    companion object {
        private val dayPattern = Regex("^[0-9]{4}([/-][0-9]{1,2}[/-][0-9]{1,2}|年[0-9]{1,2}月[0-9]{1,2}日)")
        private val clockPattern = Regex(
            "^[T ]((?:[01][0-9]|2[0-3]):[0-5][0-9])(?:(:[0-5][0-9])(?:\\.[0-9]{1,9})?)?(Z|[+-](?:0[0-9]|1[0-3]):[0-5][0-9]|[+-]14:00)?$",
        )
        private val format = DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm", Locale.ROOT).withZone(japanZone)

        fun parse(value: String): ChangeTimestamp? {
            val input = ChangeNormalizer.text(value)
            val written = dayPattern.find(input)?.value ?: return null
            val day = dateOrNull(written) ?: return null
            val suffix = input.removePrefix(written)
            if (suffix.isEmpty()) return ChangeTimestamp(day.replace("-", "/"), hasTime = false)
            val (clock, seconds, zone) = clockPattern.find(suffix)?.destructured ?: return null
            val instant = OffsetDateTime.parse(day + "T" + clock + seconds.ifEmpty { ":00" } + zone.ifEmpty { "+09:00" })
            return ChangeTimestamp(japan(instant.toInstant()), hasTime = true)
        }

        fun japan(instant: Instant): String = format.format(instant)

        fun serial(text: String, uses1904: Boolean, clock: Boolean): ChangeTimestamp? {
            val days = text.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 } ?: return null
            val date = dateOrNull(if (uses1904) shiftedFrom1904(days) else days.toString()) ?: return null
            val minute = min(floor((days - floor(days)) * 1440 + 0.0000001).toInt(), 1439)
            val suffix = if (clock) " %02d:%02d".format(Locale.ROOT, minute / 60, minute % 60) else ""
            return ChangeTimestamp(date.replace("-", "/") + suffix, hasTime = clock)
        }

        private fun dateOrNull(value: String): String? =
            try {
                ChangeNormalizer.date(value, defaultYear = null)
            } catch (_: ChangeParseError) {
                null
            }
    }
}
