package jp.n624.takupoke.core.changes

import jp.n624.takupoke.core.changes.ChangeParseError.Code

/** One action can apply to all listed rows. Each row is still saved on its own. */
data class ChangeIssueGroup(
    val code: Code,
    val column: Int,
    val rows: List<Int>,
    val printed: String = "",
    val formula: Boolean = false,
    val blankField: Boolean = false,
    val optional: Boolean = false,
    val saved: Saved? = null,
    val carryover: Carryover? = null,
) {
    sealed interface Saved {
        data object Excluded : Saved
        data object Derived : Saved
        data object Printed : Saved
        data class Field(val value: String) : Saved
    }

    data class Carryover(val original: ChangeEdits.Original, val offersPriorExclusion: Boolean)

    sealed interface Action {
        data object Exclude : Action
        data object Weekday : Action
        data class Value(val value: String) : Action
        data object Undo : Action
    }

    /** The changed parts of an open draft. */
    data class Draft(val edits: Map<Int, ChangeRowEdit>, val conflicts: Set<Int>)

    val id: String
        get() = when (saved) {
            is Saved.Excluded -> "excluded"
            is Saved.Derived -> "derived"
            is Saved.Printed -> "printed"
            is Saved.Field -> "field-$column-${rows.first()}"
            null -> "${code.name}-$column-${rows.first()}"
        }

    /** Returns the edits after the action. The iOS function changes its argument instead. */
    fun apply(action: Action, selecting: Set<Int>, headers: List<String>, edits: Map<Int, ChangeRowEdit>): Map<Int, ChangeRowEdit> {
        val result = edits.toMutableMap()
        for (row in rows) {
            if (row !in selecting) continue
            val edit = result[row]
            val changed = if (action is Action.Undo) edit?.let(::undone) else changed(action, edit ?: ChangeRowEdit(), headers)
            if (changed != null) result[row] = changed
        }
        return result
    }

    private fun undone(edit: ChangeRowEdit): ChangeRowEdit = when (saved) {
        is Saved.Excluded -> edit.copy(excluded = false)
        is Saved.Derived -> edit.copy(deriveWeekday = false)
        is Saved.Printed -> edit.copy(keepPrintedWeekday = null)
        is Saved.Field -> edit.copy(values = edit.values - column)
        null -> edit
    }

    private fun changed(action: Action, edit: ChangeRowEdit, headers: List<String>): ChangeRowEdit? = when (action) {
        is Action.Exclude -> edit.copy(excluded = true)
        is Action.Weekday -> edit.chooseDateDerivedWeekday(true)
        is Action.Undo -> null
        is Action.Value -> headers.getOrNull(column)?.let { header ->
            val filled = edit.copy(values = edit.values + (column to action.value))
            when {
                ChangeNormalizer.isWeekdayHeader(header) -> filled.chooseDateDerivedWeekday(false)
                ChangeNormalizer.token(header) == ChangeNormalizer.dateHeader && filled.keepPrintedWeekday != true ->
                    filled.copy(deriveWeekday = true)
                else -> filled
            }
        }
    }

    /** Excludes the selected conflicting rows that still equal the row of the earlier decision. */
    fun confirmExclusions(
        selecting: Set<Int>,
        table: ChangeEditTable,
        defaultYear: Int,
        edits: Map<Int, ChangeRowEdit>,
        conflicts: Set<Int>,
    ): Draft {
        if (carryover == null) return Draft(edits, conflicts)
        val confirmed = rows.filter { row ->
            row in selecting && row in conflicts && row > table.headerRow && row in 1..table.rows.size &&
                edits[row]?.isEmpty != false && table.original(row) == carryover.original &&
                table.isOriginalWeekdayOnly(row, defaultYear)
        }
        return Draft(edits + confirmed.associateWith { ChangeRowEdit(excluded = true) }, conflicts - confirmed.toSet())
    }

    companion object {
        fun savedGroups(edits: Map<Int, ChangeRowEdit>): List<ChangeIssueGroup> {
            val members = linkedMapOf<Pair<Saved, Int>, MutableList<Int>>()
            fun append(action: Saved, column: Int, row: Int) {
                members.getOrPut(action to column) { mutableListOf() }.add(row)
            }
            for ((row, edit) in edits.toSortedMap()) {
                if (edit.excluded) append(Saved.Excluded, -1, row)
                if (edit.deriveWeekday) append(Saved.Derived, -2, row)
                if (edit.keepPrintedWeekday == true) append(Saved.Printed, -3, row)
                for ((column, value) in edit.values.toSortedMap()) append(Saved.Field(value), column, row)
            }
            return members.map { (key, rows) -> ChangeIssueGroup(Code.staleConfirmation, key.second, rows, saved = key.first) }
        }

        fun groups(
            problems: Map<Int, List<ChangeParseError>>,
            table: ChangeEditTable,
            edits: Map<Int, ChangeRowEdit> = emptyMap(),
            conflicts: Set<Int> = emptySet(),
            previous: List<ChangeEdits.Entry> = emptyList(),
        ): List<ChangeIssueGroup> {
            val grouping = Grouping(table, edits, conflicts, previous.groupBy { it.original })
            for ((row, issues) in problems.toSortedMap()) issues.forEach { grouping.add(row, it) }
            return grouping.result()
        }
    }

    private class Grouping(
        val table: ChangeEditTable,
        val edits: Map<Int, ChangeRowEdit>,
        val conflicts: Set<Int>,
        val previous: Map<ChangeEdits.Original, List<ChangeEdits.Entry>>,
    ) {
        private data class Field(val code: Code, val column: Int, val blank: Boolean)
        private class Open(val group: ChangeIssueGroup, val rows: MutableList<Int>)

        private val groups = mutableListOf<Open>()
        private val fields = mutableMapOf<Field, Open>()
        private val carryovers = mutableMapOf<ChangeEdits.Original, Open>()

        fun result(): List<ChangeIssueGroup> = groups.map { it.group.copy(rows = it.rows.toList()) }

        fun add(row: Int, issue: ChangeParseError) {
            val column = issue.column ?: return
            val code = if (issue.code == Code.formulaCache && issue.calculatedWeekday != null) Code.weekdayMismatch else issue.code
            when {
                code != Code.weekdayOnly -> if (row !in conflicts) addField(row, code, column)
                row in conflicts -> addCarryover(row, column, issue)
                else -> addWeekdayOnly(weekdayOnly(row, column, issue))
            }
        }

        private fun open(group: ChangeIssueGroup): Open {
            val opened = Open(group, group.rows.toMutableList())
            groups.add(opened)
            return opened
        }

        private fun weekdayOnly(row: Int, column: Int, issue: ChangeParseError): ChangeIssueGroup {
            val cell = table.cellIssues[row]?.get(column)
            return ChangeIssueGroup(
                Code.weekdayOnly, column, listOf(row),
                printed = ChangeNormalizer.text(issue.printedWeekday.orEmpty()),
                formula = cell == Code.formula || cell == Code.formulaCache,
            )
        }

        private fun addWeekdayOnly(next: ChangeIssueGroup) {
            val last = groups.lastOrNull()
            if (last != null && last.rows.last() == next.rows.first() - 1 && last.group.copy(rows = next.rows) == next) {
                last.rows.addAll(next.rows)
            } else {
                open(next)
            }
        }

        private fun addCarryover(row: Int, column: Int, issue: ChangeParseError) {
            if (edits[row]?.isEmpty == false) return
            val original = table.original(row)
            val candidates = previous[original].orEmpty()
            if (!candidates.all { it.edit.isExclusionOnly }) return
            val existing = carryovers[original]
            if (existing != null) {
                existing.rows.add(row)
                return
            }
            val prior = candidates.isNotEmpty() && original.sources.values.none { it.startsWith(UNRESOLVED_SHARED) }
            carryovers[original] = open(weekdayOnly(row, column, issue).copy(carryover = Carryover(original, prior)))
        }

        private fun addField(row: Int, code: Code, column: Int) {
            val value = edits[row]?.values?.get(column) ?: table.rows[row - 1].getOrElse(column) { "" }
            val blank = (code == Code.year || code == Code.classes) && ChangeNormalizer.text(value).isEmpty()
            val field = Field(code, column, blank)
            val existing = fields[field]
            if (existing != null) existing.rows.add(row)
            else fields[field] = open(ChangeIssueGroup(code, column, listOf(row), blankField = blank))
        }
    }
}
