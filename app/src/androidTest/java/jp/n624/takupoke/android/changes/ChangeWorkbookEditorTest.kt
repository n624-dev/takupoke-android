package jp.n624.takupoke.android.changes

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.test.espresso.Espresso
import jp.n624.takupoke.android.shell.TakupokeTheme
import jp.n624.takupoke.core.changes.ChangeColumnLayout
import jp.n624.takupoke.core.changes.ChangeEditTable
import jp.n624.takupoke.core.changes.ChangeEdits
import jp.n624.takupoke.core.changes.ChangePreview
import jp.n624.takupoke.core.changes.ChangeRowEdit
import jp.n624.takupoke.core.changes.ChangeWorkbookReview
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.mapping.ChangePresentation
import org.junit.Assert.assertEquals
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

    private fun show(review: ChangeWorkbookReview, status: ChangeEditorStatus = ChangeEditorStatus()) {
        val preview = ChangePreview("架空資料.xlsx", 2032, records = emptyList(), warnings = emptyList(), editor = review)
        compose.setContent {
            TakupokeTheme {
                val actions = ChangeEditorActions(save = { view, edits -> saved += view to edits; null })
                ChangeWorkbookEditorView(preview, review, status, actions, ChangePresentation::source)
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
