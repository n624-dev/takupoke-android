package jp.n624.takupoke.core.reference

import java.time.Instant
import java.util.Locale
import java.util.UUID
import jp.n624.takupoke.core.common.iso8601
import jp.n624.takupoke.core.countdown.CountdownAnnouncementCoverage
import jp.n624.takupoke.core.countdown.CountdownAvailability
import jp.n624.takupoke.core.countdown.CountdownCard
import jp.n624.takupoke.core.countdown.CountdownDates
import jp.n624.takupoke.core.countdown.CountdownEventReference
import jp.n624.takupoke.core.countdown.CountdownExamProgressKey
import jp.n624.takupoke.core.countdown.CountdownLookahead
import jp.n624.takupoke.core.countdown.CountdownNotice
import jp.n624.takupoke.core.countdown.CountdownPhase
import jp.n624.takupoke.core.countdown.CountdownPreferences
import jp.n624.takupoke.core.countdown.CountdownProgress
import jp.n624.takupoke.core.countdown.CountdownProgressOrigin
import jp.n624.takupoke.core.countdown.CountdownPublicEvent
import jp.n624.takupoke.core.countdown.CountdownRange
import jp.n624.takupoke.core.countdown.CountdownReminder
import jp.n624.takupoke.core.countdown.CountdownReminderDayEdits
import kotlin.test.Test
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class CountdownReferenceTest {
    private val reference = Reference.load("countdown").jsonObject
    private val events by lazy {
        cases("events").map {
            CountdownPublicEvent(CountdownEventReference(it.int("year"), it.text("id")), dates(it.getValue("dates")), it.text("tag"))
        }
    }

    @Test
    fun phasesAndProgressMatchIos() {
        val comparison = Comparison("countdown phases")
        for (case in cases("phases")) {
            val dates = dates(case.getValue("dates"))
            val today = day(case.text("day"))
            val expected = case.without("dates", "day")
            comparison.case("${dates.title} ${case.text("day")}", expected) {
                val phase = dates.phase(today)
                mapOf(
                    "phase" to mapOf(
                        "stage" to phase::class.simpleName, "active" to phase.active,
                        "days" to if (phase is CountdownPhase.Upcoming) phase.days else 0,
                    ),
                    "lookahead" to CountdownLookahead.entries.sortedBy { it.rawValue }.map { it.includes(phase) },
                    "progress" to case.list("progress").map { it.jsonObject.text("origin") }.map { origin ->
                        mapOf("origin" to origin, "value" to fraction(dates.progress(day(origin), today)))
                    },
                )
            }
        }
        comparison.finish(minimumCases = 45)
    }

    @Test
    fun reminderInputAndTimesMatchIos() {
        val comparison = Comparison("countdown reminders")
        for (case in cases("days")) comparison.case("days '${case.text("text")}'", case) {
            val text = case.text("text")
            mapOf("text" to text, "days" to CountdownReminderDayEdits().enter(text, 0, Locale.JAPAN).second)
        }
        for (case in cases("fires")) comparison.case("fire $case", case.getValue("at")) {
            CountdownReminder(case.int("daysBefore"), case.int("hour"), case.int("minute")).fireDate(day(case.text("start")))?.epochSecond
        }
        comparison.finish(minimumCases = 27)
    }

    @Test
    fun announcementsMatchIos() {
        val comparison = Comparison("countdown origins")
        for (case in cases("origins")) {
            val id = "${case.text("exam")} ${case.ints("complete")} ${case.text("coverage")}"
            comparison.case(id, case.without("exam", "complete", "coverage")) {
                val coverage = CountdownAnnouncementCoverage.entries.first { it.name.equals(case.text("coverage"), ignoreCase = true) }
                val origin = CountdownProgressOrigin.announcement(day(case.text("exam")), events, case.ints("complete").toSet()) { coverage }
                mapOf(
                    "state" to origin::class.simpleName, "date" to origin.date?.iso8601,
                    "source" to (origin as? CountdownProgressOrigin.Announcement)?.reference?.key,
                )
            }
        }
        for (case in cases("periods")) comparison.case("period ${case.text("day")}", case) {
            val (key, start) = CountdownExamProgressKey.forClass("a".repeat(64), day(case.text("day")), events)
            mapOf(
                "day" to case.text("day"), "exam" to (key as? CountdownExamProgressKey.ClassPeriod)?.exam?.key, "start" to start.iso8601,
            )
        }
        comparison.finish(minimumCases = 139)
    }

    @Test
    fun orderHomeAndNoticesMatchIos() {
        val comparison = Comparison("countdown lists")
        for ((index, case) in cases("lists").withIndex()) {
            comparison.case("list $index", case.without("cards", "today", "now")) {
                val now = requireNotNull(case.instant("now"))
                val today = day(case.text("today"))
                val cards = case.getValue("cards").objects().map { card(it, now) }
                mapOf(
                    "sorted" to CountdownCard.sorted(cards, today).map { id(it.id) },
                    "home" to CountdownCard.home(cards, today).map { id(it.id) },
                    "finished" to cards.filter { it.isFinished(today) }.map { id(it.id) },
                    "notices" to CountdownNotice.planned(cards, now).map { "${id(it.targetID)} ${it.fireAt.epochSecond}" }.sorted(),
                )
            }
        }
        comparison.finish(minimumCases = 12)
    }

    private fun cases(key: String) = reference.getValue(key).objects()

    private fun JsonObject.without(vararg keys: String) = JsonObject(filterKeys { it !in keys })

    private fun dates(value: JsonElement) = CountdownDates(
        value.jsonObject.text("title"),
        value.jsonObject.list("ranges").map { range ->
            val (start, end) = range.jsonArray.map { day(it.jsonPrimitive.content) }
            CountdownRange(start, end)
        },
    )

    private fun fraction(progress: CountdownProgress): Any = when (progress) {
        CountdownProgress.Hidden -> "Hidden"
        CountdownProgress.Invalid -> "Invalid"
        is CountdownProgress.Value -> progress.fraction
    }

    private fun id(value: UUID) = value.toString().uppercase()

    private fun card(value: JsonObject, now: Instant) = CountdownCard(
        id = UUID.fromString(value.text("id")),
        title = "架空予定",
        dates = value["dates"].orNull()?.let(::dates),
        preferences = CountdownPreferences(
            showsOnHome = value.flag("home"),
            lookahead = CountdownLookahead.entries.first { it.rawValue == value.int("lookahead") },
            notifications = value.flag("notifications"),
            reminders = value.list("reminders").map { reminder ->
                val (before, hour, minute) = reminder.jsonArray.map { it.jsonPrimitive.int }
                CountdownReminder(before, hour, minute)
            },
        ),
        availability = CountdownAvailability.entries.first { it.name.equals(value.text("state"), ignoreCase = true) },
        reference = value.textOrNull("event")?.let { CountdownEventReference(2032, it) },
        publicSourceFreshUntil = value.intOrNull("freshSeconds")?.let { now.plusSeconds(it.toLong()) },
    )
}
