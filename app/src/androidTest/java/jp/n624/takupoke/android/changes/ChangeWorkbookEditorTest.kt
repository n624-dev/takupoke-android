package jp.n624.takupoke.android.changes

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.espresso.Espresso
import jp.n624.takupoke.android.shell.TakupokeTheme
import jp.n624.takupoke.core.changes.ChangeColumnLayout
import jp.n624.takupoke.core.changes.ChangeEditTable
import jp.n624.takupoke.core.changes.ChangeEdits
import jp.n624.takupoke.core.changes.ChangeIssueGroup
import jp.n624.takupoke.core.changes.ChangePreview
import jp.n624.takupoke.core.changes.ChangeRowEdit
import jp.n624.takupoke.core.changes.ChangeWorkbookReview
import jp.n624.takupoke.core.changes.ChangeWorkbookVerification
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.mapping.ChangePresentation
import jp.n624.takupoke.core.materials.FileOperationState
import jp.n624.takupoke.core.materials.MaterialsModelState
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

private val headers = listOf("学 年", "学科・クラス", "月日", "曜日", "時限", "変更前", "変更後")
private val valid = listOf("2", "ZZ", "2032-04-05", "月", "1", "架空科目A", "架空科目B")
private val weekdayOnly = listOf("", "", "", "火", "", "", "")
private val withoutYear = listOf("", "ZZ", "2032-04-06", "火", "2", "架空科目C", "架空科目D")

private fun review(
    vararg rows: List<String>,
    names: List<String> = headers,
    confirmLayout: Boolean = false,
    conflicts: Set<Int> = emptySet(),
    previous: (ChangeEditTable) -> List<ChangeEdits.Entry> = { emptyList() },
): ChangeWorkbookReview {
    val table = ChangeEditTable("架空シート", names, listOf(names) + rows, headerRow = 1)
    return ChangeWorkbookReview(
        sheets = listOf(table.sheet), table = table,
        layout = ChangeColumnLayout(table.sheet, 1, original = names, headers = names),
        requiresLayoutConfirmation = confirmLayout, conflicts = conflicts, previous = previous(table),
    )
}

class ChangeWorkbookEditorTest {
    @get:Rule val compose = createComposeRule()
    private val saved = mutableListOf<Pair<ChangeWorkbookReview, Map<Int, ChangeRowEdit>>>()
    private val materials = MutableStateFlow(MaterialsModelState())
    private val visible = mutableStateOf(true)
    private lateinit var draft: ChangeEditorDraft

    private fun show(
        review: ChangeWorkbookReview,
        status: ChangeEditorStatus = ChangeEditorStatus(),
        openSheet: (String, Int?) -> Unit = { _, _ -> },
    ) {
        val preview = ChangePreview("架空資料.xlsx", 2032, records = emptyList(), warnings = emptyList(), editor = review)
        materials.value = MaterialsModelState(changePreview = preview)
        compose.setContent {
            TakupokeTheme {
                val state by materials.collectAsState()
                if (!visible.value || state.changePreview == null) return@TakupokeTheme
                val holder = viewModel { ChangeEditorHolder(materials) }
                draft = holder.draft(preview, review)
                val actions = ChangeEditorActions(
                    openSheet = openSheet,
                    save = { view, edits ->
                        saved += view to edits
                        materials.value = state.copy(operation = FileOperationState(busy = true))
                        null
                    },
                    cancelOperation = { materials.value = state.copy(operation = FileOperationState(lastOperationWasCancelled = true)) },
                )
                ChangeWorkbookEditorView(draft, status.copy(busy = status.busy || state.busy), actions, ChangePresentation::source)
            }
        }
    }

    private fun await(tag: String) = compose.waitUntil(10_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }

    private fun reveal(tag: String, list: String = "detail-list") {
        await(list)
        compose.waitUntil(10_000) { runCatching { compose.onNodeWithTag(list).performScrollToNode(hasTestTag(tag)) }.isSuccess }
    }

    private fun click(tag: String, list: String = "detail-list") {
        reveal(tag, list)
        compose.onNodeWithTag(tag).performClick()
    }

    private fun awaitApply() = compose.waitUntil(10_000) {
        compose.onAllNodes(hasTestTag("change-apply") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
    }

    private fun apply() {
        awaitApply()
        compose.onNodeWithTag("change-apply").performClick()
        compose.onNodeWithTag("change-apply-confirm").performClick()
    }

    private fun expandLayout() {
        reveal("change-layout-settings")
        compose.onNode(hasText(tr("シート・見出しの設定"))).performClick()
    }

    @Test fun groupsAreDecidedAndSavedOnlyAfterConfirmation() {
        show(review(valid, weekdayOnly, withoutYear))
        await("change-pending-row-count")
        compose.onNodeWithTag("change-pending-row-count").assertTextEquals(tr("あと%lld行の確認が必要です。", 2))
        compose.onNodeWithTag("change-apply").assertIsNotEnabled()

        click("change-group-weekdayOnly-3-3")
        click("change-select-all")
        click("change-exclude-selected")
        click("change-group-year-0-4")
        click("change-select-row-4")
        reveal("change-group-value")
        compose.onNodeWithTag("change-group-value").performTextReplacement("2")
        click("change-enter-selected")

        awaitApply()
        compose.onNodeWithTag("change-apply").performClick()
        assertTrue(saved.isEmpty())
        compose.onNodeWithTag("change-apply-confirm").performClick()
        val edits = saved.single().second
        assertEquals(ChangeRowEdit(excluded = true), edits[3])
        assertEquals(mapOf(0 to "2"), edits.getValue(4).values)
    }

    @Test fun rowIsCorrectedByField() {
        show(review(valid, withoutYear))
        click("change-group-year-0-3")
        click("change-editor-row-3")
        reveal("change-editor-field-0", "change-editor-form-3")
        compose.onNodeWithTag("change-editor-field-0").performTextReplacement("2")
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasText(tr("確認する項目"))).fetchSemanticsNodes().isEmpty()
        }
        Espresso.closeSoftKeyboard()
        repeat(2) { Espresso.pressBack() }
        apply()
        assertEquals("2", saved.single().second.getValue(3).values[0])
    }

    @Test fun undoingTheLastGroupClearsEditedWhileVerificationRuns() {
        val edit = ChangeRowEdit(values = mapOf(0 to "2"))
        show(review(withoutYear).copy(edits = mapOf(2 to edit)))
        awaitApply()
        click("change-edited-rows")
        await("change-saved-field-0-2")
        compose.runOnIdle {
            val groups = draft.savedGroups
            draft.apply(groups.single(), ChangeIssueGroup.Action.Undo, setOf(2))
            assertTrue(draft.savedGroups.isEmpty())
            assertEquals(listOf(2), groups.single().rows)
        }
        compose.waitUntil(10_000) { draft.isVerified }
        compose.onNodeWithTag("change-saved-field-0-2").assertDoesNotExist()
        compose.onNode(hasText(tr("修正済み"))).assertExists()
    }

    @Test fun bulkEditsRequireFreshVerificationAndStillMatchingRows() {
        val edit = ChangeRowEdit(values = mapOf(0 to "2"))
        show(review(withoutYear, withoutYear).copy(edits = mapOf(2 to edit, 3 to edit)))
        awaitApply()
        compose.runOnIdle {
            val group = draft.savedGroups.single()
            val selected = group.rows.toSet()
            draft.update(2) { it.copy(values = mapOf(0 to "3")) }
            assertFalse(draft.apply(group, ChangeIssueGroup.Action.Undo, selected))
            assertEquals("3", draft.edit(2).values[0])
            assertEquals("2", draft.edit(3).values[0])
            draft.accept(ChangeWorkbookVerification.evaluate(draft.view, draft.edits, draft.year), draft.input)
            assertTrue(draft.apply(group, ChangeIssueGroup.Action.Value("4"), selected))
            assertEquals("3", draft.edit(2).values[0])
            assertEquals("4", draft.edit(3).values[0])
        }
    }

    @Test fun savingBlocksQueuedInputUntilCancellationOrFailure() {
        show(review(valid))
        expandLayout()
        apply()
        compose.onNodeWithTag("change-editor-header-row").assertDoesNotExist()
        compose.runOnIdle {
            draft.setHeader(0, "架空項目")
            draft.update(2) { it.copy(excluded = true) }
            assertEquals(headers, draft.view.table.headers)
            assertTrue(draft.edits.isEmpty())
        }
        compose.onNode(hasText(tr("中止"))).performClick()
        reveal("change-editor-header-row")
        apply()
        compose.runOnIdle { materials.value = materials.value.copy(operation = FileOperationState(failed = true)) }
        reveal("change-editor-header-0")
        compose.onNodeWithTag("change-editor-header-0").performTextReplacement("架空項目")
        compose.runOnIdle { assertEquals("架空項目", draft.view.table.headers[0]) }
    }

    @Test fun completedSaveReleasesTheDraftOnlyWhenThePreviewEnds() {
        show(review(valid))
        awaitApply()
        val original = draft
        val opened = materials.value
        compose.runOnIdle { visible.value = false }
        compose.onNodeWithTag("change-apply").assertDoesNotExist()
        compose.runOnIdle { visible.value = true }
        apply()
        compose.runOnIdle {
            assertSame(original, draft)
            materials.value = MaterialsModelState()
        }
        compose.onNodeWithTag("change-apply").assertDoesNotExist()
        compose.runOnIdle { materials.value = opened }
        awaitApply()
        compose.runOnIdle { assertNotSame(original, draft) }
    }

    @Test fun reselectingTheSheetOrHeaderKeepsUnsavedInput() {
        val opened = mutableListOf<Pair<String, Int?>>()
        val view = review(valid).copy(sheets = listOf("架空シート", "架空別表"))
        show(view) { sheet, row -> opened += sheet to row }
        expandLayout()
        reveal("change-editor-header-0")
        compose.onNodeWithTag("change-editor-header-0").performTextReplacement("架空項目")
        Espresso.closeSoftKeyboard()
        val picker = tr("対象シート")
        compose.onNodeWithTag("detail-list").performScrollToNode(hasText(picker))
        compose.onNode(hasText(picker)).performClick()
        compose.onNode(hasText(view.table.sheet) and isSelected()).performClick()
        val submit = tr("指定した行を見出しにする")
        compose.onNode(hasText(submit)).performClick()
        assertTrue(opened.isEmpty())
        compose.onNodeWithTag("change-editor-header-row").performTextReplacement("2")
        Espresso.closeSoftKeyboard()
        compose.onNode(hasText(submit)).performClick()
        assertEquals(listOf(view.table.sheet to 2), opened)
    }

    @Test fun unconfirmedLayoutCannotBeApplied() {
        show(review(valid, confirmLayout = true))
        await("change-layout-settings")
        compose.waitForIdle()
        compose.onNodeWithTag("change-apply").assertIsNotEnabled()
        compose.onNodeWithTag("detail-list").performScrollToNode(hasText(tr("このシートと見出しを使う")))
        compose.onNode(hasText(tr("このシートと見出しを使う"))).performClick()
        apply()
        assertEquals(false, saved.single().first.requiresLayoutConfirmation)
    }

    @Test fun missingRequiredHeaderIsReported() {
        show(review(valid, names = headers.map { if (it == "月日") "架空項目" else it }))
        reveal("change-review-operation-warning")
        compose.onNodeWithTag("change-review-operation-warning").assertIsDisplayed()
        compose.onNodeWithTag("change-apply").assertIsNotEnabled()
    }

    @Test fun staleReviewCannotBeSaved() {
        show(review(valid), ChangeEditorStatus(actionFailure = "架空の理由"))
        reveal("change-review-operation-warning")
        compose.waitForIdle()
        compose.onNodeWithTag("change-apply").assertIsNotEnabled()
    }

    @Test fun earlierExclusionIsConfirmedAgain() {
        show(
            review(valid, weekdayOnly, conflicts = setOf(3)) { table ->
                listOf(ChangeEdits.Entry(row = 9, original = table.original(3), occurrences = 1, edit = ChangeRowEdit(excluded = true)))
            },
        )
        click("change-group-weekdayOnly-3-3")
        click("change-select-all")
        click("change-confirm-carryover-exclusion")
        apply()
        assertEquals(true, saved.single().second.getValue(3).excluded)
        assertEquals(emptySet<Int>(), saved.single().first.conflicts)
    }

    @Test fun conflictingRowCanKeepItsOwnInput() {
        show(review(valid, conflicts = setOf(2)))
        click("change-editor-row-2")
        await("change-editor-form-2")
        compose.onNode(hasText(tr("この行の入力を使う"))).performClick()
        Espresso.pressBack()
        apply()
        assertTrue(saved.single().second.isEmpty())
    }
}
