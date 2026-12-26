package jp.n624.takupoke.core.personal

import jp.n624.takupoke.core.common.PreferenceStore
import jp.n624.takupoke.core.common.japanZone
import jp.n624.takupoke.core.l10n.AppLanguage
import jp.n624.takupoke.core.l10n.L10n
import jp.n624.takupoke.core.l10n.tr
import java.security.MessageDigest
import java.text.Normalizer
import java.time.Instant
import java.time.LocalDate
import java.util.Locale
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/**
 * An event read from the user's calendars. It is shown over the timetable and never sent or used to judge lessons,
 * cancellations or changes. Only the widgets' snapshot saves names, times and colors.
 */
data class PersonalEvent(
    val id: String,
    val title: String,
    val calendarTitle: String,
    val location: String?,
    val span: Span,
    /** The calendar's own color; null when it has none. */
    val color: PersonalEventColor? = null,
) {
    sealed interface Span {
        /** Calendar days without a time; both ends are included. */
        data class AllDay(val first: LocalDate, val last: LocalDate) : Span
        data class Timed(val start: Instant, val end: Instant) : Span
    }
}

/** A calendar's color as sRGB components from 0 to 1. */
@Serializable
data class PersonalEventColor(val red: Double, val green: Double, val blue: Double)

/** The first minute after the range; [IntRange] itself includes its last one. An empty range keeps its place. */
internal val IntRange.upperBound: Int get() = last + 1

internal fun IntRange.overlaps(other: IntRange): Boolean =
    !isEmpty() && !other.isEmpty() && first <= other.last && other.first <= last

/** All empty [IntRange]s are equal; here their places count. */
internal fun IntRange.isSameTime(other: IntRange): Boolean = first == other.first && last == other.last

/** The part of the calendar events that belongs to one day. */
object PersonalEventDay {
    data class Item(
        val event: PersonalEvent,
        /** Minutes from midnight in Japan on this day; null for an all-day event, `start until start` without a length. */
        val minutes: IntRange?,
    )

    const val dayMinutes = 24 * 60
    private const val minuteMillis = 60_000L

    /** Compares whole characters, as iOS does: "𠮷" comes after "Ａ", although its UTF-16 units are lower. */
    private val characterOrder = Comparator<String> { first, second ->
        val left = characters(first)
        val right = characters(second)
        left.zip(right).firstOrNull { it.first != it.second }?.let { it.first.compareTo(it.second) }
            ?: left.size.compareTo(right.size)
    }

    private fun characters(text: String) = Normalizer.normalize(text, Normalizer.Form.NFC).codePoints().toArray()

    /** The part of each event on [day]: all-day events first, then by start, end and title. */
    fun items(events: List<PersonalEvent>, day: LocalDate): List<Item> {
        val midnight = day.atStartOfDay(japanZone).toInstant().toEpochMilli()
        return events.mapNotNull { event ->
            when (val span = event.span) {
                is PersonalEvent.Span.AllDay -> if (span.first <= day && day <= span.last) Item(event, null) else null
                is PersonalEvent.Span.Timed -> minutes(span, midnight)?.let { Item(event, it) }
            }
        }.sortedWith(
            compareBy<Item>({ it.minutes?.first ?: -1 }, { it.minutes?.upperBound ?: -1 })
                .thenBy(characterOrder) { it.event.title }.thenBy(characterOrder) { it.event.id }
        )
    }

    private fun minutes(span: PersonalEvent.Span.Timed, midnight: Long): IntRange? {
        if (span.start > span.end) return null
        val lower = Math.floorDiv(span.start.toEpochMilli() - midnight, minuteMillis)
        // Seconds of a started minute still belong to the event.
        val upper = -Math.floorDiv(midnight - span.end.toEpochMilli(), minuteMillis)
        // An event without a length belongs to the minute it starts in.
        val belongs = if (lower == upper) lower >= 0 && lower < dayMinutes else lower < dayMinutes && upper > 0
        if (!belongs) return null
        return maxOf(0L, lower).toInt() until minOf(dayMinutes.toLong(), upper).toInt()
    }

    /** Whether a timed event overlaps any of the minutes a lesson is in session. */
    fun overlaps(item: Item, lesson: List<IntRange>): Boolean {
        val event = item.minutes ?: return false
        return lesson.any { if (event.isEmpty()) event.first in it else event.overlaps(it) }
    }

    /** TalkBack for a lesson that a box covers or frames; empty when there is none. */
    fun overlapValue(items: List<Item>, lesson: List<IntRange>): String {
        val titles = items.filter { overlaps(it, lesson) }.map { it.event.title }
        return if (titles.isEmpty()) "" else tr("重なる個人予定、%@", titles.joinToString("、"))
    }
}

/** Swift's `PersonalEventRow.time`: the time of an event as text, for the app's rows and the widgets. */
fun personalEventTime(item: PersonalEventDay.Item): String {
    val minutes = item.minutes ?: return tr("終日")
    val start = clock(minutes.first)
    return if (minutes.isEmpty()) start else start + personalEventTimeSeparator() + clock(minutes.upperBound)
}

fun personalEventTimeSeparator(): String = if (L10n.language == AppLanguage.ENGLISH) "–" else "〜"

/** The end of a day is 24:00. */
private fun clock(minute: Int): String = String.format(Locale.ROOT, "%02d:%02d", minute / 60, minute % 60)

/** How an event from exactly a lesson's start to a lesson's end is drawn, in the timetable and in the week widget. */
@Serializable
enum class PersonalEventExactStyle {
    /** A frame with the event's name, so that the lesson stays readable. */
    frame,

    /** A box over the lesson, like every other event. */
    filled;

    companion object {
        fun of(rawValue: String?): PersonalEventExactStyle? = entries.firstOrNull { it.name == rawValue }
    }
}

/** What the today's-timetable widget keeps when a day has more rows than fit. */
@Serializable
enum class PersonalEventWidgetPriority {
    /** Lessons and events that have ended make room first. */
    upcoming,

    /** Events take only the rows that the lessons leave. */
    lessons,

    /** The day from its start, as in the list without events. */
    earliest;

    companion object {
        fun of(rawValue: String?): PersonalEventWidgetPriority? = entries.firstOrNull { it.name == rawValue }
    }
}

/** What the widgets' snapshot takes from the calendars. */
data class WidgetPersonalEvents(
    val days: Map<LocalDate, List<PersonalEventDay.Item>>,
    val style: PersonalEventExactStyle,
    val priority: PersonalEventWidgetPriority,
    val calendars: Set<String>,
)

/**
 * The user's choices for the calendar link. Everything starts off: after linking, chosen calendars appear in the
 * timetable only; Home and the widgets need their own switches.
 */
object PersonalEventSettings {
    const val enabledKey = "personalEventsEnabled"
    const val calendarsKey = "personalEventsCalendars"
    const val showsInTimetableKey = "personalEventsInTimetable"
    const val showsOnHomeKey = "personalEventsOnHome"
    const val showsInWidgetsKey = "personalEventsInWidgets"
    const val exactStyleKey = "personalEventsExactStyle"
    const val widgetPriorityKey = "personalEventsWidgetPriority"

    /** Whether the widgets' snapshot needs the events; nothing reads a calendar for it otherwise. */
    fun usesWidgets(defaults: PreferenceStore): Boolean =
        defaults.boolean(enabledKey).value && defaults.boolean(showsInWidgetsKey).value &&
            calendars(defaults.string(calendarsKey).value).isNotEmpty()

    fun calendars(value: String): Set<String> =
        try {
            Json.decodeFromString<List<String>>(value).toSet()
        } catch (_: SerializationException) {
            emptySet()
        }

    fun encode(calendars: Set<String>): String = Json.encodeToString(calendars.sorted())

    /** Lets a widget reject a previous selection after a restart without saving the calendar identifiers. */
    fun widgetSelection(calendars: Set<String>): String = MessageDigest.getInstance("SHA-256")
        .digest(encode(calendars).encodeToByteArray()).joinToString("") { "%02x".format(it) }
}
