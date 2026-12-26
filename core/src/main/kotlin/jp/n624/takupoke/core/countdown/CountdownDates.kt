package jp.n624.takupoke.core.countdown

import java.math.BigDecimal
import java.text.NumberFormat
import java.text.ParsePosition
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.util.Locale
import java.util.UUID
import jp.n624.takupoke.core.common.LocalDateSerializer
import jp.n624.takupoke.core.common.SchoolDate
import jp.n624.takupoke.core.common.addingDays
import jp.n624.takupoke.core.common.dateInJapan
import jp.n624.takupoke.core.common.daysUntil
import jp.n624.takupoke.core.events.SchoolEventsPayload
import jp.n624.takupoke.core.l10n.tr
import kotlin.math.min
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Required
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

internal object UuidSerializer : KSerializer<UUID> {
    override val descriptor = PrimitiveSerialDescriptor("jp.n624.takupoke.countdown.UUID", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: UUID) = encoder.encodeString(value.toString())
    override fun deserialize(decoder: Decoder): UUID = UUID.fromString(decoder.decodeString())
}

/** Dates are saved with a four-digit year, so nothing outside these years may be accepted. */
internal val LocalDate.isValidCalendarDay: Boolean get() = year in 1..9999

internal fun validTitle(title: String): Boolean = title.isNotBlank() && title.encodeToByteArray().size <= 4096

@Serializable
data class CountdownRange(
    @Serializable(with = LocalDateSerializer::class) val start: LocalDate,
    @Serializable(with = LocalDateSerializer::class) val end: LocalDate,
) {
    val valid: Boolean get() = start.isValidCalendarDay && end.isValidCalendarDay && start <= end
}

@Serializable
data class CountdownDates(val title: String, val ranges: List<CountdownRange>) {
    val start: LocalDate get() = ranges.first().start
    val end: LocalDate get() = ranges.last().end

    val valid: Boolean
        get() = validTitle(title) && ranges.isNotEmpty() && ranges.all { it.valid } &&
            ranges.zipWithNext().all { (first, second) -> first.end < second.start }

    fun phase(on: LocalDate): CountdownPhase = when {
        on < start -> CountdownPhase.Upcoming(on.daysUntil(start))
        on > end -> CountdownPhase.Finished
        start == end -> CountdownPhase.Today
        on == start -> CountdownPhase.FirstDay
        on == end -> CountdownPhase.LastDay
        else -> CountdownPhase.InProgress
    }

    fun progress(from: LocalDate?, on: LocalDate): CountdownProgress {
        if (from == null) return CountdownProgress.Hidden
        if (!from.isValidCalendarDay) return CountdownProgress.Invalid
        val total = from.daysUntil(start)
        if (total <= 0) return CountdownProgress.Invalid
        if (on < from) return CountdownProgress.Hidden
        return CountdownProgress.Value(min(1.0, from.daysUntil(on).toDouble() / total))
    }

    companion object {
        /** Null when a published date cannot be used. */
        fun of(event: SchoolEventsPayload.IdentifiedEvent): CountdownDates? {
            val ranges = event.ranges.map { range ->
                CountdownRange(
                    SchoolDate(iso8601 = range.startDate) ?: return null,
                    SchoolDate(iso8601 = range.endDate) ?: return null,
                )
            }
            return CountdownDates(event.title, ranges).takeIf { it.valid }
        }
    }
}

sealed interface CountdownPhase {
    data class Upcoming(val days: Int) : CountdownPhase
    data object Today : CountdownPhase
    data object FirstDay : CountdownPhase
    data object InProgress : CountdownPhase
    data object LastDay : CountdownPhase
    data object Finished : CountdownPhase

    val active: Boolean get() = this !is Upcoming && this != Finished
}

sealed interface CountdownProgress {
    data object Hidden : CountdownProgress
    data object Invalid : CountdownProgress
    data class Value(val fraction: Double) : CountdownProgress
}

@Suppress("EnumEntryName")
@Serializable
enum class CountdownLookahead(val rawValue: Int) {
    always(0), month(30), fortnight(14), week(7);

    fun includes(phase: CountdownPhase): Boolean = when (phase) {
        CountdownPhase.Finished -> false
        is CountdownPhase.Upcoming -> this == always || phase.days <= rawValue
        else -> true
    }
}

@Serializable
data class CountdownReminder(val daysBefore: Int, val hour: Int, val minute: Int) {
    val valid: Boolean get() = daysBefore in 0..maximumDaysBefore && hour in 0..23 && minute in 0..59
    val key: String get() = "$daysBefore-$hour-$minute"

    fun fireDate(start: LocalDate): Instant? {
        if (!valid) return null
        val day = try {
            start.addingDays(-daysBefore)
        } catch (_: DateTimeException) {
            return null
        }
        return day.dateInJapan(hour, minute)
    }

    companion object {
        const val maximumDaysBefore = 365_000
        val defaults = listOf(CountdownReminder(7, 20, 0), CountdownReminder(1, 20, 0))
    }
}

/** The text being typed into the reminder rows. A row keeps an unfinished text until it is a complete number. */
@Serializable
data class CountdownReminderDayEdits(private val inputs: Map<Int, Input> = emptyMap()) {
    @Serializable
    data class Input(val text: String, val days: Int?)

    val hasInvalidInput: Boolean get() = inputs.values.any { it.days == null }

    fun text(at: Int): String? = inputs[at]?.text

    /** The edits with the new text, and the number of days when the text is complete and in range. */
    fun enter(text: String, at: Int, locale: Locale = Locale.getDefault()): Pair<CountdownReminderDayEdits, Int?> {
        val days = days(text.trim(), locale)
        return CountdownReminderDayEdits(inputs + (at to Input(text, days))) to days
    }

    fun endEditing(at: Int): CountdownReminderDayEdits =
        if (inputs[at]?.days != null) CountdownReminderDayEdits(inputs - at) else this

    fun remove(at: Int): CountdownReminderDayEdits =
        CountdownReminderDayEdits((inputs - at).mapKeys { (key, _) -> if (key > at) key - 1 else key })

    private fun days(text: String, locale: Locale): Int? {
        if (text.isEmpty()) return null
        val value = if (text.all(Char::isDigit)) {
            BigDecimal(text.map { Character.digit(it, 10) }.joinToString(""))
        } else {
            // Accept grouping only in the exact form the screen itself shows.
            val format = NumberFormat.getIntegerInstance(locale)
            val position = ParsePosition(0)
            val parsed = format.parse(text, position) ?: return null
            if (position.index != text.length || format.format(parsed) != text) return null
            parsed.toString().toBigDecimalOrNull() ?: return null
        }
        val maximum = BigDecimal(CountdownReminder.maximumDaysBefore)
        return if (value >= BigDecimal.ZERO && value <= maximum) value.toInt() else null
    }
}

@Serializable
data class CountdownPreferences(
    @Required val showsOnHome: Boolean = true,
    @Required val lookahead: CountdownLookahead = CountdownLookahead.always,
    @Serializable(with = LocalDateSerializer::class) val progressStart: LocalDate? = null,
    @Required val notifications: Boolean = false,
    @Required val reminders: List<CountdownReminder> = CountdownReminder.defaults,
    val progressEnabled: Boolean? = null,
    val progressLabel: String? = null,
) {
    val showsProgress: Boolean get() = progressEnabled ?: (progressStart != null)
    val displayedProgressLabel: String get() = (progressLabel ?: defaultProgressLabel).trim()

    val valid: Boolean
        get() = progressStart?.isValidCalendarDay != false && reminders.isNotEmpty() &&
            reminders.toSet().size == reminders.size && reminders.all { it.valid }

    companion object {
        val defaultProgressLabel: String get() = tr("設定期間の経過率")
    }
}
