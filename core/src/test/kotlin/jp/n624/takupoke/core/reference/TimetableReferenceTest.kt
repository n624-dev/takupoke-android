package jp.n624.takupoke.core.reference

import jp.n624.takupoke.core.changes.ChangeAnalysis
import jp.n624.takupoke.core.common.iso8601
import jp.n624.takupoke.core.common.monday
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.pdf.PDFAnalysis
import jp.n624.takupoke.core.pdf.PDFEventClassification
import jp.n624.takupoke.core.pdf.PDFEventClassification.EventType
import jp.n624.takupoke.core.pdf.PDFSchoolEvent
import jp.n624.takupoke.core.timetable.TimetableDaySchedule
import jp.n624.takupoke.core.timetable.TimetableSchedule
import jp.n624.takupoke.core.timetable.TimetableSchedule.GridBlock.Content
import kotlin.test.Test
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** Lessons, special timetables, changes and events of one day, and the reachable and displayed weeks. */
class TimetableReferenceTest {
    @Test
    fun daySchedulesMatchIos() {
        val comparison = Comparison("schedule")
        for (case in Reference.cases("schedule")) comparison.case(case.text("id"), case.getValue("expected")) { result(case) }
        comparison.finish(minimumCases = 88)
    }

    @Test
    fun selectableClassesMatchIos() {
        val comparison = Comparison("classes")
        comparison.case("classes", Reference.load("small").jsonObject.getValue("classes")) { TimetableSchedule.selectableClasses.sorted() }
        comparison.finish()
    }

    private fun result(case: JsonObject): Any {
        val input = case.obj("input")
        val day = day(case.text("day"))
        val className = case.text("className")
        val includes = case.flag("includesChanges")
        val timetable = Reference.timetable(input.getValue("timetable"))
        val rows = input.getValue("changes").objects().map(Reference::change)
        val changes = ChangeAnalysis(
            sourceDigest = "fictional", sourceName = "fictional.xlsx", defaultYear = 2032, parsedAt = Reference.epoch, records = rows,
        )
        val events = PDFAnalysis(
            kind = MaterialKind.events, sourceDigest = "fictional", sourceName = "fictional", parsedAt = Reference.epoch,
            schoolYear = 2032, lessons = emptyList(), events = input.getValue("events").objects().map(::event), notices = emptyList(),
        )
        val specials = Reference.specials(input.getValue("specials"))
        val schedule = TimetableDaySchedule(timetable, changes, events, specials, includes)
        val blocks = TimetableSchedule.positioned(schedule.blocks(day, className, international = false)).map { item ->
            val block = item.block
            val (kind, subject) = when (val content = block.content) {
                is Content.Normal -> "normal" to content.lesson.names.subject
                is Content.Special -> content.item.kind.name to content.item.lesson.subject
                is Content.Change -> "change" to content.change.afterSubject
            }
            mapOf(
                "start" to block.startPeriod, "end" to block.endPeriod, "lane" to item.lane, "kind" to kind, "subject" to subject,
                "time" to Reference.clock(schedule.cardTime(block, day, className)),
            )
        }
        val bounds = TimetableSchedule.reachableWeekBounds(day, listOf(className), timetable, changes, events, includes, specials)
        val shown = TimetableSchedule.displayedDays(
            day.monday, listOf(className), timetable, changes, events, includes, isInternationalStudent = false, specials = specials,
        )
        return mapOf(
            "blocks" to blocks, "lower" to bounds.start.iso8601, "upper" to bounds.endInclusive.iso8601,
            "days" to shown.map { it.iso8601 }, "missingCount" to schedule.missingMessages(day, className).size,
            "commonTimes" to (1..12).map {
                Reference.clock(schedule.commonPeriodTime(it, shown, listOf(className), international = false))
            },
            "changeTimes" to rows.map { row -> schedule.changeTimeRanges(row).map(Reference::clock) },
        )
    }

    private fun event(row: JsonObject) = PDFSchoolEvent(
        date = row.text("date"), scope = "全クラス", title = row.text("title"), page = 0, apiTag = row.text("tag"),
        classification = PDFEventClassification(
            // The reference writes "none" for the events that do not decide anything about the lessons.
            EventType.entries.firstOrNull { it.name == row.text("classification") } ?: EventType.special,
            row.intOrNull("scheduleDay"),
        ),
    )
}
