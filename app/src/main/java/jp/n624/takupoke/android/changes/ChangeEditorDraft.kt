package jp.n624.takupoke.android.changes

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import jp.n624.takupoke.core.changes.ChangeEdits
import jp.n624.takupoke.core.changes.ChangeIssueGroup
import jp.n624.takupoke.core.changes.ChangeParseError
import jp.n624.takupoke.core.changes.ChangePreview
import jp.n624.takupoke.core.changes.ChangeRowEdit
import jp.n624.takupoke.core.changes.ChangeWorkbookReview
import jp.n624.takupoke.core.changes.ChangeWorkbookVerification
import jp.n624.takupoke.core.materials.MaterialsModelState
import java.util.UUID
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch

/** Keeps the entered corrections while the activity is recreated, for example when the screen turns. */
internal class ChangeEditorHolder(private val materials: StateFlow<MaterialsModelState>) : ViewModel() {
    private var draft: ChangeEditorDraft? = null

    fun draft(preview: ChangePreview, initial: ChangeWorkbookReview): ChangeEditorDraft {
        draft?.takeIf { it.documentID == initial.id }?.let { return it }
        val next = ChangeEditorDraft(preview, initial)
        android.util.Log.i("DraftProbe", "new draft=${System.identityHashCode(next)} document=${next.documentID}")
        draft = next
        // The preview can end while the activity is being recreated.
        viewModelScope.launch {
            materials.takeWhile { it.changePreview?.editor?.id == next.documentID }.collect {
                if (!it.busy) next.saving = false
            }
            if (draft === next) draft = null
        }
        return next
    }
}

internal sealed interface EditorPage {
    data object Edited : EditorPage
    data object All : EditorPage
    data object Preview : EditorPage
    data class Row(val row: Int) : EditorPage
    data class Group(val group: ChangeIssueGroup) : EditorPage
}

/** Unsaved corrections and their latest check. Nothing here changes the saved result. */
internal class ChangeEditorDraft(val preview: ChangePreview, initial: ChangeWorkbookReview) {
    /** Everything the check depends on. */
    data class VerificationInput(
        val headers: List<String>,
        val edits: Map<Int, ChangeRowEdit>,
        val conflicts: Set<Int>,
        val previous: List<ChangeEdits.Entry>,
        val requiresLayoutConfirmation: Boolean,
    )

    val documentID: UUID = initial.id
    val year: Int = preview.defaultYear ?: 0
    var view by mutableStateOf(initial)
        private set
    var edits by mutableStateOf<Map<Int, ChangeRowEdit>>(initial.edits)
        private set
    var headerNumber by mutableStateOf(initial.layout.headerRow.toString())
    var layoutOpened by mutableStateOf(false)
    var confirming by mutableStateOf(false)
    var saving by mutableStateOf(false)
    var saveError by mutableStateOf<String?>(null)
    val path = mutableStateListOf<EditorPage>()

    var result by mutableStateOf<ChangeWorkbookVerification?>(null)
        private set
    private var verifiedInput by mutableStateOf<VerificationInput?>(null)

    val input get() = VerificationInput(view.table.headers, edits, view.conflicts, view.previous, view.requiresLayoutConfirmation)
    val isVerified get() = verifiedInput == input
    val canApply get() = !saving && result?.viable == true && isVerified && !view.requiresLayoutConfirmation

    val issues: Map<Int, List<ChangeParseError>> get() = result?.issues.orEmpty()
    val groups: List<ChangeIssueGroup> get() = result?.groups.orEmpty()
    val savedGroups: List<ChangeIssueGroup> get() = if (isVerified) result?.savedGroups.orEmpty() else emptyList()
    val suggestions: ChangeIssueGroup? get() = result?.suggestions
    val pending: Set<Int> get() = issues.keys + view.conflicts
    val editedRows: List<Int> get() = edits.filterValues { !it.isEmpty }.keys.sorted()

    /** The review to save: the confirmed headings belong to the layout as well. */
    val reviewToSave get() = view.copy(layout = view.layout.copy(headers = view.table.headers))

    fun edit(row: Int) = edits[row] ?: ChangeRowEdit()

    fun update(row: Int, change: (ChangeRowEdit) -> ChangeRowEdit) {
        android.util.Log.i("DraftProbe", "update row=$row saving=$saving from=${edit(row)} to=${change(edit(row))} draft=${System.identityHashCode(this)}", Throwable("by"))
        if (!saving) edits = edits + (row to change(edit(row)))
    }

    fun resetRow(row: Int) { android.util.Log.i("DraftProbe", "reset $row"); if (!saving) edits = edits - row }

    fun setHeader(column: Int, value: String) {
        if (saving) return
        val headers = view.table.headers.toMutableList().also { it[column] = value }
        view = view.copy(table = view.table.copy(headers = headers))
    }

    fun confirmLayout() { if (!saving) view = reviewToSave.copy(requiresLayoutConfirmation = false) }

    fun resolveConflict(row: Int) { if (!saving) view = view.copy(conflicts = view.conflicts - row) }

    /** The group's decision for the chosen rows. Carried-over rows are checked again before they are excluded. */
    fun apply(group: ChangeIssueGroup, action: ChangeIssueGroup.Action, rows: Set<Int>): Boolean {
        val targets = rows intersect activeRows(group)
        if (targets.isEmpty()) return false
        if (group.carryover != null) {
            val confirmed = group.confirmExclusions(targets, view.table, year, edits, view.conflicts)
            view = view.copy(conflicts = confirmed.conflicts)
            edits = confirmed.edits
        } else {
            edits = group.apply(action, targets, view.table.headers, edits)
        }
        return true
    }

    fun removePrevious(index: Int) {
        if (!saving) view = view.copy(previous = view.previous.filterIndexed { i, _ -> i != index })
    }

    /** Publishes a finished check unless the input changed while it ran. */
    fun accept(result: ChangeWorkbookVerification, checked: VerificationInput) {
        if (input != checked) return
        this.result = result
        saveError = null
        verifiedInput = checked
    }

    /** The rows of an open group that still have its problem. */
    fun activeRows(group: ChangeIssueGroup): Set<Int> {
        if (saving || !isVerified) return emptySet()
        val listed = group.rows.toSet()
        if (group.saved != null) {
            val current = savedGroups.firstOrNull { it.saved == group.saved && it.column == group.column }?.rows.orEmpty()
            return current.toSet().intersect(listed) - view.conflicts
        }
        val live = if (group.optional) listOfNotNull(suggestions) else groups
        val matching = live.filter {
            it.code == group.code && it.column == group.column && it.printed == group.printed && it.formula == group.formula &&
                it.blankField == group.blankField && it.carryover == group.carryover
        }.flatMap { it.rows }.toSet().intersect(listed)
        return if (group.carryover == null) matching - view.conflicts else matching.intersect(view.conflicts)
    }
}
