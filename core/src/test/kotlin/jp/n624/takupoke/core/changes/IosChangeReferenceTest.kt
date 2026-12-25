package jp.n624.takupoke.core.changes

import jp.n624.takupoke.core.materials.MaterialLibrary
import jp.n624.takupoke.core.notifications.ScheduleNotificationSnapshot.Change
import jp.n624.takupoke.core.special.TimetableDisplayText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private val JsonElement.text: String get() = jsonPrimitive.content

/** Fictional rows and workbooks whose expected results were produced by the iOS code. */
class IosChangeReferenceTest {
    private val rules = Json.parseToJsonElement(fixture("ios-rules.json")).jsonObject

    private fun cases(section: String) = rules.getValue(section).jsonArray.map { it.jsonObject }

    private fun resolve(case: JsonObject): ChangeResolution {
        val rows = case.getValue("rows").jsonArray.map { row -> row.jsonArray.map { it.text } }
        return ChangeNormalizer.resolve(rows, case.getValue("defaultYear").jsonPrimitive.int)
    }

    @Test
    fun normalizedRowsMatch() {
        for (case in cases("normalizer")) {
            val actual = try {
                mapOf("records" to resolve(case).records.map { it.referenceFields() })
            } catch (error: ChangeParseError) {
                mapOf("error" to error.code.name, "row" to error.row)
            }
            assertEquals(case["expected"], json(actual), case["id"].toString())
        }
    }

    @Test
    fun changeRulesMatch() {
        for (case in cases("rules")) {
            val resolution = resolve(case)
            assertEquals(case["records"], json(resolution.records.map(::detail)), case["id"].toString())
            assertEquals(case["unresolved"], json(resolution.unresolved.map(::pending)), case["id"].toString())
        }
        assertEquals(rules["classes"], json(SchoolClassCatalog.selectable.sorted()))
    }

    private fun detail(row: ScheduleChange) = row.referenceFields() + mapOf(
        "kind" to TimetableDisplayText.changeKind(row), "displayPeriod" to TimetableDisplayText.changePeriod(row),
        "detailPeriods" to row.detailPeriods, "notificationPeriod" to ScheduleChange.notificationPeriod(row.period),
        "displayedNote" to row.displayedNote, "reason" to row.reason, "sourceRow" to row.sourceRow,
        "sourceClasses" to row.sourceClasses, "hasMultipleTargets" to row.hasMultipleTargets,
        "pending" to row.allTargets?.pending?.let(::scope), "occurrence" to row.notificationOccurrence,
        "retained" to (row.retainedFrom != null),
    )

    private fun pending(target: ChangeUnresolvedTargets) = mapOf(
        "sourceRow" to target.sourceRow, "date" to target.date, "period" to target.period, "summary" to target.summary,
        "confirmed" to target.confirmed, "scope" to scope(target.scope),
    )

    private fun scope(scope: ChangeUnresolvedTargets.Scope) = mapOf(
        "schoolYear" to scope.schoolYear, "grades" to scope.grades, "reason" to scope.reason.name, "label" to scope.label,
    )

    /** Workbooks that are corrected by hand and then replaced by newer versions of the same file. */
    @Test
    fun editedWorkbooksMatch() {
        Json.parseToJsonElement(fixture("ios-editor.json")).jsonArray.map { it.jsonObject }.forEachIndexed { index, case ->
            temporary { root ->
                val session = EditorSession(MaterialLibrary(root), case.getValue("schoolYear").jsonPrimitive.int)
                val sheets = mutableListOf<String>()
                case.getValue("steps").jsonArray.map { it.jsonObject }.forEachIndexed { step, expected ->
                    val name = "case $index, step $step"
                    val sheet = expected.getValue("sheet").text
                    if (sheet !in sheets) sheets += sheet
                    val parts = case.getValue("parts").jsonObject.mapValuesTo(mutableMapOf()) { it.value.text }
                    parts[SHEET] = sheet
                    assertEquals(expected["acquired"], json(session.acquire(parts, "fictional-${sheets.indexOf(sheet)}")), "$name acquired")
                    session.correct(expected.getValue("correction").jsonObject, name)
                }
            }
        }
    }
}

private class EditorSession(private val library: MaterialLibrary, private val year: Int) {
    private val labels = mutableMapOf<String, String>()

    fun acquire(parts: WorkbookParts, digest: String): Map<String, Any?> {
        library.acquire(parts, digest)
        return attempt {
            if (library.record.source.personalChanges?.year != year) {
                library.reanalyzeChanges(year)
                return@attempt
            }
            val view = library.changeEditor(year)
            learn(view.table.schoolNoticeRecords(year) {}.orEmpty())
            library.reconcileChangeEdits(view, year)
            if (view.requiresLayoutConfirmation || view.conflicts.isNotEmpty()) {
                throw ChangeParseError(ChangeParseError.Code.staleConfirmation)
            }
            save(view, view.edits, manual = false)
        }
    }

    fun correct(expected: JsonObject, name: String) {
        val opened = try {
            library.changeEditor(year)
        } catch (error: ChangeParseError) {
            assertEquals(expected["openError"]?.text, error.code.name, name)
            return
        }
        assertEquals(expected["opened"], json(shown(opened, opened.edits) + layout(opened)), "$name opened")
        for ((row, prior) in expected.getValue("prior").jsonObject) {
            val entries = opened.previous.filter { it.original == opened.table.original(row.toInt()) }
            assertEquals(prior, json(entries.map { opened.table.priorEdit(it, row.toInt(), year)?.let { fields(it) } }), "$name prior $row")
        }
        val entered = expected.getValue("entered").jsonObject
        val edits = entered.getValue("edits").jsonObject.entries.associate { (row, edit) -> row.toInt() to edit(edit.jsonObject) }
        val view = opened.copy(requiresLayoutConfirmation = false, conflicts = emptySet())
        assertEquals(entered, json(shown(view, edits)), "$name entered")
        assertEquals(expected["saved"], json(attempt { save(view, edits, manual = true) }), "$name saved")
    }

    private fun save(view: ChangeWorkbookReview, edits: Map<Int, ChangeRowEdit>, manual: Boolean) =
        library.saveChangeEditor(view, year, library.record.selectionIdentity, library.record.digest, edits, manual)

    private fun attempt(body: () -> Unit): Map<String, Any?> {
        val error = try {
            body()
            null
        } catch (error: ChangeParseError) {
            error.code.name
        }
        return mapOf("error" to error, "result" to result())
    }

    private fun learn(rows: List<ScheduleChange>) {
        for (row in rows) labels[Change.from(row).fingerprint] = label(row)
    }

    private fun label(row: ScheduleChange) = listOf(
        row.changeDate, row.displayClassName, ScheduleChange.notificationPeriod(row.period), row.beforeSubject, row.afterSubject,
        row.teacher, row.room, row.note, TimetableDisplayText.changeKind(row), row.notificationOccurrence?.toString().orEmpty(),
    ).joinToString("|")

    private fun known(fingerprint: String) = labels[fingerprint] ?: "unknown"
    private fun known(fingerprints: List<String>) = fingerprints.map { known(it) }.sorted()

    private fun result(): Map<String, Any?>? {
        val analysis = library.state.changeAnalysis ?: return null
        learn(analysis.records)
        learn(analysis.retainedRecords.flatMap { it.records })
        return mapOf(
            "records" to analysis.records.map { fields(it) },
            "pending" to analysis.pendingTargets.map { mapOf("row" to it.sourceRow, "original" to it.original) },
            "retained" to analysis.retainedRecords.map { edition ->
                edition.records.map { listOf(label(it), it.retainedPeriods.orEmpty().joinToString(",")) }
            },
            "undone" to known(analysis.undonePersonalNoticeFingerprints.orEmpty()),
            "evidence" to analysis.manualNoticeEvidence?.let { evidence ->
                mapOf(
                    "personal" to known(evidence.personalResults), "protected" to known(evidence.protectedPreviousResults),
                    "exclusions" to known(evidence.verifiedExclusions),
                    "originals" to evidence.verifiedOriginals.entries.associate { known(it.key) to known(it.value) },
                )
            },
        )
    }

    private fun fields(row: ScheduleChange) = row.referenceFields() + mapOf(
        "sourceRow" to row.sourceRow, "reason" to row.reason, "updated" to row.updated?.display, "original" to row.originalForDisplay,
        "personal" to listOf(row.personallyEdited == true, row.personalReason == true, row.personalUpdate == true),
    )

    private fun fields(edit: ChangeRowEdit) = mapOf(
        "values" to edit.values, "excluded" to edit.excluded, "derive" to edit.deriveWeekday, "keep" to (edit.keepPrintedWeekday == true),
    )

    private fun edit(fields: JsonObject) = ChangeRowEdit(
        values = fields.getValue("values").jsonObject.entries.associate { it.key.toInt() to it.value.text },
        excluded = fields.getValue("excluded").jsonPrimitive.boolean,
        deriveWeekday = fields.getValue("derive").jsonPrimitive.boolean,
        keepPrintedWeekday = if (fields.getValue("keep").jsonPrimitive.boolean) true else null,
    )

    private fun fields(group: ChangeIssueGroup) = mapOf(
        "id" to group.id, "rows" to group.rows, "printed" to group.printed, "formula" to group.formula, "blank" to group.blankField,
        "saved" to (group.saved as? ChangeIssueGroup.Saved.Field)?.value, "carryover" to group.carryover?.offersPriorExclusion,
    )

    private fun fields(entry: ChangeEdits.Entry) = mapOf(
        "row" to entry.row, "edit" to fields(entry.edit),
        "shown" to entry.original.values.indices.map { entry.displayValue(it, edited = false) },
        "entered" to entry.edit.values.keys.associateWith { entry.displayValue(it, edited = true) },
    )

    private fun layout(view: ChangeWorkbookReview) = mapOf(
        "headers" to view.table.headers, "original" to view.layout.original, "headerRow" to view.layout.headerRow,
        "width" to view.layout.physicalWidth, "confirm" to view.requiresLayoutConfirmation, "rows" to view.table.rowIDs,
        "conflicts" to view.conflicts.sorted(), "previous" to view.previous.map { fields(it) },
    )

    private fun shown(view: ChangeWorkbookReview, edits: Map<Int, ChangeRowEdit>): Map<String, Any?> {
        val table = view.table
        try {
            learn(table.schoolNoticeRecords(year) {}.orEmpty())
        } catch (_: ChangeParseError) {
            // The reference ignores this too.
        }
        val check = ChangeWorkbookVerification.evaluate(view, edits, year)
        return mapOf(
            "edits" to edits.mapValues { fields(it.value) },
            "summaries" to table.rowIDs.map { table.summary(it, edits[it] ?: ChangeRowEdit(), year) },
            "issues" to check.issues.mapValues { (_, issues) ->
                issues.map { listOf(it.code.name, it.column?.toString().orEmpty(), it.competingColumn?.toString().orEmpty()) }
            },
            "groups" to check.groups.map { fields(it) }, "saved" to check.savedGroups.map { fields(it) },
            "suggested" to check.suggestions?.rows.orEmpty(), "viable" to check.viable, "count" to check.recordCount,
            "failed" to (check.error != null), "pendingRows" to check.pendingTargetRows,
        )
    }
}
