package jp.n624.takupoke.core.changes

import jp.n624.takupoke.core.changes.ChangeParseError.Code

/** What the editor shows about the current draft. */
data class ChangeWorkbookVerification(
    val issues: Map<Int, List<ChangeParseError>> = emptyMap(),
    val groups: List<ChangeIssueGroup> = emptyList(),
    val suggestions: ChangeIssueGroup? = null,
    val savedGroups: List<ChangeIssueGroup> = emptyList(),
    val viable: Boolean = false,
    val recordCount: Int? = null,
    val pendingTargetRows: Int = 0,
    val error: String? = null,
) {
    companion object {
        /** Whatever [check] throws passes through; it is never shown as an error of the workbook. */
        fun evaluate(
            view: ChangeWorkbookReview,
            edits: Map<Int, ChangeRowEdit>,
            year: Int,
            check: () -> Unit = {},
        ): ChangeWorkbookVerification {
            check()
            val savedGroups = ChangeIssueGroup.savedGroups(edits)
            val result = try {
                evaluated(view, edits, year, check).copy(savedGroups = savedGroups)
            } catch (error: ChangeParseError) {
                check()
                ChangeWorkbookVerification(savedGroups = savedGroups, error = error.message)
            }
            check()
            return result
        }

        private fun evaluated(
            view: ChangeWorkbookReview, edits: Map<Int, ChangeRowEdit>, year: Int, check: () -> Unit,
        ): ChangeWorkbookVerification {
            val table = view.table
            val issues = table.review(edits, year, check)
            val viable = view.conflicts.isEmpty() && issues.values.flatten().all { it.code == Code.unknownAll }
            // The same input already passed the review, so only the final model is checked here.
            val resolution =
                if (viable && !view.requiresLayoutConfirmation) table.recordsAfterReview(edits, year, check) else null
            return ChangeWorkbookVerification(
                issues = issues,
                groups = ChangeIssueGroup.groups(issues, table, edits, view.conflicts, view.previous),
                suggestions = emptyWeekdays(view, edits, year, check),
                viable = viable,
                recordCount = resolution?.records?.size,
                pendingTargetRows = resolution?.unresolved?.size ?: 0,
            )
        }

        /** Rows whose empty weekday could be filled in from the date. */
        private fun emptyWeekdays(
            view: ChangeWorkbookReview, edits: Map<Int, ChangeRowEdit>, year: Int, check: () -> Unit,
        ): ChangeIssueGroup? {
            val table = view.table
            val weekday = table.weekdayColumn ?: return null
            val rows = table.rowIDs.filter { row ->
                check()
                val edit = edits[row] ?: ChangeRowEdit()
                val undecided = !edit.excluded && !edit.deriveWeekday && edit.keepPrintedWeekday != true &&
                    table.cellIssues[row]?.get(weekday) == null && row !in view.conflicts
                if (!undecided) return@filter false
                val values = table.values(at = row, edit = edit, defaultYear = year)
                ChangeNormalizer.text(values[weekday]).isEmpty() && table.normalizedDate(values, row, edit, year) != null
            }
            return if (rows.isEmpty()) null else ChangeIssueGroup(Code.weekdayMismatch, weekday, rows, optional = true)
        }
    }
}
