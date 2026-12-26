package jp.n624.takupoke.core.countdown

import java.time.LocalDate
import jp.n624.takupoke.core.common.LocalDateSerializer
import jp.n624.takupoke.core.common.addingDays
import jp.n624.takupoke.core.common.previousMonth
import jp.n624.takupoke.core.common.schoolYear
import jp.n624.takupoke.core.events.SchoolEventsPayload
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class CountdownEventReference(val year: Int, val eventID: String) {
    val valid: Boolean get() = year in 1900..9998 && SchoolEventsPayload.validEventID(eventID)
    val key: String get() = "$year:$eventID"
}

data class CountdownPublicEvent(val reference: CountdownEventReference, val dates: CountdownDates, val tag: String) {
    val id: String get() = reference.key

    companion object {
        val order: Comparator<CountdownPublicEvent> =
            compareBy<CountdownPublicEvent> { it.dates.start }.thenBy { it.dates.end }.thenBy { it.id }
    }
}

/** Only the published data is stable. Source evidence, dates and notice plans are evaluated on every update. */
class CountdownEventCache {
    class Index(payloads: Map<Int, SchoolEventsPayload>) {
        val events: List<CountdownPublicEvent> = payloads.entries.flatMap { (year, payload) ->
            payload.identifiedEvents.orEmpty().mapNotNull { event ->
                CountdownDates.of(event)?.let { CountdownPublicEvent(CountdownEventReference(year, event.eventId), it, event.tag) }
            }
        }.sortedWith(CountdownPublicEvent.order)
        val completeYears: Set<Int> = payloads.filterValues { it.identifiedEvents != null }.keys.toSet()
        val byReference: Map<CountdownEventReference, CountdownPublicEvent> = events.associateBy { it.reference }
    }

    private var payloads: Map<Int, SchoolEventsPayload> = emptyMap()
    private var cached = Index(emptyMap())

    @Synchronized
    fun index(next: Map<Int, SchoolEventsPayload>): Index {
        if (payloads != next) {
            cached = Index(next)
            payloads = next.toMap()
        }
        return cached
    }
}

@Suppress("EnumEntryName")
enum class CountdownAnnouncementCoverage { missing, checking, unavailable }

sealed interface CountdownProgressOrigin {
    data object Pending : CountdownProgressOrigin
    data object Checking : CountdownProgressOrigin
    data object Unavailable : CountdownProgressOrigin
    data object Unset : CountdownProgressOrigin
    data class Announcement(val day: LocalDate, val reference: CountdownEventReference) : CountdownProgressOrigin
    data class Custom(val day: LocalDate) : CountdownProgressOrigin

    val date: LocalDate?
        get() = when (this) {
            is Announcement -> day
            is Custom -> day
            Pending, Checking, Unavailable, Unset -> null
        }

    companion object {
        /** The latest 試験発表 from one month before the exam up to the day before it. */
        fun announcement(
            before: LocalDate,
            events: List<CountdownPublicEvent>,
            completeYears: Set<Int>,
            unconfirmedYear: (Int) -> CountdownAnnouncementCoverage = { CountdownAnnouncementCoverage.missing },
        ): CountdownProgressOrigin {
            val lower = before.previousMonth() ?: return Pending
            val last = before.addingDays(-1)
            val nearest = events
                .filter { it.dates.title.trim() == "試験発表" && it.dates.start >= lower && it.dates.start < before }
                .minWithOrNull(
                    compareByDescending<CountdownPublicEvent> { it.dates.start }
                        .thenBy { it.reference.year }.thenBy { it.reference.eventID },
                )
            val firstRelevantYear = (nearest?.dates?.start ?: lower).schoolYear
            val unresolved = (firstRelevantYear..last.schoolYear).filter { it !in completeYears }.map(unconfirmedYear)
            return when {
                CountdownAnnouncementCoverage.checking in unresolved -> Checking
                CountdownAnnouncementCoverage.unavailable in unresolved -> Unavailable
                unresolved.isNotEmpty() -> Pending
                nearest != null -> Announcement(nearest.dates.start, nearest.reference)
                else -> Unset
            }
        }
    }
}

/** The exam that a custom progress start belongs to. */
@Serializable
sealed interface CountdownExamProgressKey {
    @Serializable
    @SerialName("school")
    data class School(val exam: CountdownEventReference) : CountdownExamProgressKey

    @Serializable
    @SerialName("classPeriod")
    data class ClassPeriod(val scope: String, val exam: CountdownEventReference) : CountdownExamProgressKey

    @Serializable
    @SerialName("classDay")
    data class ClassDay(
        val scope: String,
        @Serializable(with = LocalDateSerializer::class) val day: LocalDate,
    ) : CountdownExamProgressKey

    val isPrivate: Boolean get() = this !is School

    val valid: Boolean
        get() = when (this) {
            is School -> exam.valid
            is ClassPeriod -> validScope(scope) && exam.valid
            is ClassDay -> validScope(scope) && day.isValidCalendarDay
        }

    companion object {
        private fun validScope(scope: String): Boolean = scope.length == 64 && scope.all { it in '0'..'9' || it in 'a'..'f' }

        /** The key, and the exam start before which the announcement is searched. */
        fun forClass(scope: String, day: LocalDate, events: List<CountdownPublicEvent>): Pair<CountdownExamProgressKey, LocalDate> {
            val match = events.filter { event -> event.tag == "テスト" && event.dates.ranges.any { day in it.start..it.end } }
                .singleOrNull() ?: return ClassDay(scope, day) to day
            return ClassPeriod(scope, match.reference) to match.dates.start
        }
    }
}

@Serializable
data class CountdownCustomProgress(
    val key: CountdownExamProgressKey,
    @Serializable(with = LocalDateSerializer::class) val date: LocalDate,
) {
    companion object {
        fun valid(entries: List<CountdownCustomProgress>, isPrivate: Boolean): Boolean =
            entries.all { it.key.valid && it.key.isPrivate == isPrivate && it.date.isValidCalendarDay } &&
                entries.map { it.key }.toSet().size == entries.size

        fun replacing(
            key: CountdownExamProgressKey,
            with: LocalDate?,
            entries: List<CountdownCustomProgress>,
        ): List<CountdownCustomProgress> =
            entries.filter { it.key != key } + listOfNotNull(with?.let { CountdownCustomProgress(key, it) })
    }
}

data class CountdownExamProgress(
    val key: CountdownExamProgressKey,
    val goal: LocalDate,
    val origin: CountdownProgressOrigin,
)

@Serializable
sealed interface CountdownOriginEdit {
    @Serializable
    data class Change(
        val key: CountdownExamProgressKey,
        @Serializable(with = LocalDateSerializer::class) val date: LocalDate?,
        val useUnlinked: Boolean,
    ) : CountdownOriginEdit

    @Serializable
    data object DiscardUnlinked : CountdownOriginEdit
}
