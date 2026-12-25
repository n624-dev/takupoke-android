package jp.n624.takupoke.core.reference

import jp.n624.takupoke.core.common.addingDays
import jp.n624.takupoke.core.common.dateInJapan
import jp.n624.takupoke.core.personal.PersonalEvent
import jp.n624.takupoke.core.personal.PersonalEvent.Span
import jp.n624.takupoke.core.personal.PersonalEventDay
import jp.n624.takupoke.core.personal.PersonalEventExactStyle
import jp.n624.takupoke.core.personal.PersonalEventGrid
import jp.n624.takupoke.core.personal.PersonalEventGrid.Style
import kotlin.test.Test
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class PersonalEventsReferenceTest {
    private val reference = Reference.load("personalEvents").jsonObject
    private val day = day(reference.text("day"))

    @Test
    fun eventsOfOneDayMatchIos() {
        val comparison = Comparison("personal events day")
        comparison.case("items", reference.getValue("items")) {
            val lesson = reference.list("lesson").map { requireNotNull(range(it)) }
            PersonalEventDay.items(reference.getValue("events").objects().map(::event), day).map { item ->
                mapOf(
                    "id" to item.event.id, "start" to (item.minutes?.first ?: -1), "end" to (item.minutes?.let { it.last + 1 } ?: -1),
                    "overlaps" to PersonalEventDay.overlaps(item, lesson),
                )
            }
        }
        comparison.finish()
    }

    @Test
    fun boxesOverTheWeekMatchIos() {
        val comparison = Comparison("personal events grid")
        for ((index, case) in reference.getValue("grids").objects().withIndex()) {
            val style = PersonalEventExactStyle.valueOf(case.text("style"))
            val expected = JsonObject(case.filterKeys { it in setOf("origins", "height", "boxes", "outlines") })
            comparison.case("grid $index $style", expected) {
                val days = case.getValue("days").objects().map(::gridDay)
                val heights = case.list("heights").map { it.jsonPrimitive.double }
                val spacing = case.number("spacing")
                val scale = case.number("scale")
                val grid = PersonalEventGrid(days, heights, spacing, scale, style)
                mapOf(
                    "origins" to grid.rowOrigins.map(Reference::rounded), "height" to Reference.rounded(grid.height),
                    "boxes" to boxes(grid.days),
                    "outlines" to boxes(PersonalEventGrid.outlines(days, heights, spacing, scale, style)),
                )
            }
        }
        comparison.finish(minimumCases = 180)
    }

    private fun event(value: JsonObject): PersonalEvent {
        val first = value.intOrNull("first")
        val span = if (first != null) {
            Span.AllDay(day.addingDays(first), day.addingDays(value.int("last")))
        } else {
            val midnight = requireNotNull(day.dateInJapan())
            Span.Timed(midnight.plusSeconds(value.int("start").toLong()), midnight.plusSeconds(value.int("end").toLong()))
        }
        return event(value.text("id"), value.text("title"), span)
    }

    private fun event(id: String, title: String, span: Span) =
        PersonalEvent(id = id, title = title, calendarTitle = "架空カレンダー", location = null, span = span)

    /** The reference writes the first minute and the one after the last; an empty list is an unknown time. */
    private fun range(value: JsonElement): IntRange? = value.jsonArray.map { it.jsonPrimitive.int }
        .takeIf { it.size == 2 }?.let { (first, end) -> first until end }

    private fun gridDay(value: JsonObject) = PersonalEventGrid.Day(
        items = value.list("items").mapIndexed { index, minutes ->
            PersonalEventDay.Item(event("e$index", "予定", Span.AllDay(day, day)), range(minutes))
        },
        periods = value.list("periods").map(::range),
        lessons = value.list("lessons").map { lesson ->
            val numbers = lesson.jsonArray.map { it.jsonPrimitive.int }
            PersonalEventGrid.Lesson(numbers[0]..numbers[1], if (numbers.size == 4) numbers[2] until numbers[3] else null)
        },
    )

    private fun boxes(days: List<List<PersonalEventGrid.Box>>) = days.map { boxes ->
        boxes.map { box ->
            val style = when (val style = box.style) {
                is Style.Filled -> listOf("filled", style.lane, style.lanes)
                is Style.Frame -> listOf("frame", style.index, style.count)
                is Style.Outline -> listOf("outline", style.index, 0)
            }
            listOf(box.item.event.id, Reference.rounded(box.y), Reference.rounded(box.height)) + style
        }
    }
}
