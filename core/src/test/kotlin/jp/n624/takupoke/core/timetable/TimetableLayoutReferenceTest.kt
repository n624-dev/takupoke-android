package jp.n624.takupoke.core.timetable

import jp.n624.takupoke.core.changes.ChangeAnalysis
import jp.n624.takupoke.core.changes.ChangeNormalizer
import jp.n624.takupoke.core.changes.retainLastKnown
import jp.n624.takupoke.core.reference.Comparison
import jp.n624.takupoke.core.reference.Reference
import jp.n624.takupoke.core.reference.day
import jp.n624.takupoke.core.reference.flag
import jp.n624.takupoke.core.reference.int
import jp.n624.takupoke.core.reference.list
import jp.n624.takupoke.core.reference.text
import jp.n624.takupoke.core.reference.texts
import jp.n624.takupoke.core.timetable.TimetableSchedule.GridBlock.Content
import kotlin.test.Test
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive

/** Cards, lanes, kept previous changes and times of one or two classes, compared with the iOS source. */
class TimetableLayoutReferenceTest {
    private val results = listOf("laneCount", "emptyPeriods", "placements", "examSubjects", "commonTimes")

    @Test
    fun dayLayoutsMatchIos() {
        val comparison = Comparison("cards")
        Reference.cases("cards").forEachIndexed { index, case ->
            comparison.case("card $index", JsonObject(case.filterKeys { it in results })) { result(case) }
        }
        comparison.finish(minimumCases = 180)
    }

    private fun analysis(case: JsonObject, key: String, digest: String): ChangeAnalysis {
        val year = case.int("schoolYear")
        val rows = case.list(key).map { row -> row.jsonArray.map { it.jsonPrimitive.content } }
        return ChangeAnalysis(digest, "$digest.xlsx", year, Reference.epoch, ChangeNormalizer.resolve(rows, defaultYear = year))
    }

    private fun result(case: JsonObject): Any {
        val day = day(case.text("day"))
        val classes = case.texts("classes")
        val international = case.flag("international")
        val includes = case.flag("includesChanges")
        val timetable = Reference.timetable(case.getValue("timetable"))
        val specials = Reference.specials(case.getValue("specials"))
        val changes = analysis(case, "rows", "fictional-current")
            .retainLastKnown(analysis(case, "previousRows", "fictional-previous"))
        val schedule = TimetableDaySchedule(timetable, changes, null, specials, includes)
        val layout = TimetableSchedule.dayLayout(day, classes, timetable, changes, includes, null, specials, international)
        val placements = layout.placements.map { item ->
            val block = item.card.block
            val content = block.content
            val (kind, subject) = when (content) {
                is Content.Normal -> "normal" to content.lesson.names.subject
                is Content.Special -> "special" to content.item.lesson.subject
                is Content.Change -> (if (content.change.retainedFrom == null) "change" else "retained") to content.change.afterSubject
            }
            val times = item.card.blocks.zip(item.card.classNames).map { (card, name) -> schedule.cardTime(card, day, name) }.distinct()
            val related = (content as? Content.Change)?.let { schedule.relatedChanges(it.change, day, classes) }.orEmpty()
            mapOf(
                "classes" to item.card.classNames, "start" to block.startPeriod, "end" to block.endPeriod, "lane" to item.lane,
                "x" to Reference.rounded(item.startLane), "width" to Reference.rounded(item.laneSpan), "kind" to kind,
                "subject" to subject, "international" to item.card.isInternational, "time" to Reference.clock(times.singleOrNull()),
                "related" to related.map {
                    listOf(it.displayClassName, it.afterSubject, it.period, (it.retainedFrom != null).toString())
                },
            )
        }
        return mapOf(
            "laneCount" to layout.laneCount, "emptyPeriods" to layout.emptyPeriods(9), "placements" to placements,
            "examSubjects" to schedule.examSubjects(day, classes, international),
            "commonTimes" to (1..9).map { Reference.clock(schedule.commonPeriodTime(it, listOf(day), classes, international)) },
        )
    }
}
