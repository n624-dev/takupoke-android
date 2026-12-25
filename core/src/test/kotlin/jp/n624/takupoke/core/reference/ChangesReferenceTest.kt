package jp.n624.takupoke.core.reference

import jp.n624.takupoke.core.changes.ChangeAnalysis
import jp.n624.takupoke.core.changes.ChangeNormalizer
import jp.n624.takupoke.core.changes.ChangeParseError
import jp.n624.takupoke.core.changes.ChangeUnresolvedTargets
import jp.n624.takupoke.core.changes.ScheduleChange
import jp.n624.takupoke.core.changes.changeKind
import jp.n624.takupoke.core.changes.changePeriod
import jp.n624.takupoke.core.common.SchoolDate
import jp.n624.takupoke.core.mapping.ChangeBaseCandidate
import jp.n624.takupoke.core.mapping.ChangeComparison
import jp.n624.takupoke.core.mapping.ChangeListRow
import jp.n624.takupoke.core.mapping.MappingRules
import jp.n624.takupoke.core.mapping.presenting
import jp.n624.takupoke.core.special.TimetableDisplayText
import jp.n624.takupoke.core.timetable.TimetableDaySchedule
import kotlin.test.Test
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive

/** Rows of a change workbook: normalisation, 「全」, kinds, periods and the list. */
class ChangesReferenceTest {
    private val mapping = MappingRules(emptyList(), emptyList(), emptyList(), emptyList())

    @Test
    fun normalizedRowsMatchIos() {
        val comparison = Comparison("changeNormalizer")
        for (case in Reference.cases("changeNormalizer")) comparison.case(case.text("id"), case.getValue("expected")) {
            try {
                mapOf("records" to ChangeNormalizer.parse(rows(case.getValue("rows")), case.int("defaultYear")).map(Reference::json))
            } catch (error: ChangeParseError) {
                mapOf("error" to error.code.name, "row" to error.row)
            }
        }
        comparison.finish(minimumCases = 11)
    }

    @Test
    fun changeRulesMatchIos() {
        val comparison = Comparison("changeRules")
        for (case in Reference.cases("changeRules")) {
            val expected = JsonObject(case.filterKeys { it in setOf("records", "unresolved", "list") })
            comparison.case(case.text("id"), expected) { result(case) }
        }
        comparison.finish(minimumCases = 8)
    }

    private fun rows(value: JsonElement) = value.jsonArray.map { row -> row.jsonArray.map { it.jsonPrimitive.content } }

    private fun result(case: JsonObject): Any {
        val year = case.int("defaultYear")
        val resolution = ChangeNormalizer.resolve(rows(case.getValue("rows")), year)
        val changes = ChangeAnalysis(
            sourceDigest = "fictional", sourceName = "fictional.xlsx", defaultYear = year, parsedAt = Reference.epoch,
            records = resolution.records,
        )
        val timetable = Reference.timetable(case.getValue("timetable"))
        val schedule = TimetableDaySchedule(timetable, changes, null, emptyList(), includesChanges = true)
        return mapOf(
            "records" to resolution.records.map(::detail),
            "unresolved" to resolution.unresolved.map {
                mapOf(
                    "sourceRow" to it.sourceRow, "date" to it.date, "period" to it.period, "summary" to it.summary,
                    "confirmed" to it.confirmed, "scope" to scope(it.scope),
                )
            },
            "list" to list(resolution.records, schedule),
        )
    }

    private fun scope(value: ChangeUnresolvedTargets.Scope?): Any? = value?.let {
        mapOf("schoolYear" to it.schoolYear, "grades" to it.grades, "reason" to it.reason.name, "label" to it.label)
    }

    private fun detail(row: ScheduleChange): Any {
        val names = mapping.presenting(row)
        return Reference.json(row) + mapOf(
            "kind" to TimetableDisplayText.changeKind(row), "displayPeriod" to TimetableDisplayText.changePeriod(row),
            "detailPeriods" to row.detailPeriods, "notificationPeriod" to ScheduleChange.notificationPeriod(row.period),
            "displayedNote" to row.displayedNote, "reason" to row.reason, "sourceRow" to row.sourceRow,
            "sourceClasses" to row.sourceClasses, "hasMultipleTargets" to row.hasMultipleTargets,
            "pending" to scope(row.allTargets?.pending), "occurrence" to row.notificationOccurrence,
            "retained" to (row.retainedFrom != null),
            "names" to listOf(names.before, names.after).flatMap { listOf(it.subject, it.teacher, it.room) },
        )
    }

    private fun list(records: List<ScheduleChange>, schedule: TimetableDaySchedule): Any {
        fun comparison(change: ScheduleChange): ChangeComparison {
            val day = SchoolDate(iso8601 = change.changeDate)
            val candidates = if (day == null) emptyMap() else change.detailPeriods.orEmpty().associateWith { period ->
                schedule.sourceIndex.slot(day, period, change.displayClassName, includesChanges = false).baseLessons
                    .map { ChangeBaseCandidate(it.names, ChangeBaseCandidate.Source.regular) }
            }
            return ChangeComparison(change, mapping.presenting(change), candidates)
        }
        return ChangeListRow.rows(records, ::comparison).map { item ->
            val parts = item.combinedParts ?: comparison(item.group[0]).summaryParts
            mapOf(
                "classes" to item.group.map { it.displayClassName }, "combined" to (item.cancelled != null), "notes" to item.notes,
                "text" to ChangeComparison.text(parts), "emphasized" to parts.filter { it.emphasized }.map { it.text },
            )
        }
    }
}
