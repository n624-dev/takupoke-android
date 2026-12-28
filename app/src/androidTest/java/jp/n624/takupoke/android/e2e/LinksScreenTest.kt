package jp.n624.takupoke.android.e2e

import androidx.compose.ui.test.*
import jp.n624.takupoke.android.account.SignInActivity
import jp.n624.takupoke.android.testing.*
import jp.n624.takupoke.core.common.HttpRequest
import jp.n624.takupoke.core.common.HttpResponse
import jp.n624.takupoke.core.l10n.tr
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class LinksScreenTest : ScreenFlow() {
    private val publicURL = "${SampleData.API}/v2/links/public"
    private val campusURL = "${SampleData.API}/v2/links/campus"
    private val guidance = tr("学内ネットワークに接続すると、学内限定のリンクも表示されます。")
    private val outside = HttpResponse(403, body = """{"error":{"code":"OUTSIDE_SCHOOL_NETWORK"}}""".encodeToByteArray())

    private fun openLinks() {
        onMain { data.preferences.setupPresented.value = true }
        launch()
        compose.tap("tab-links")
        compose.await(hasText("架空リンク1"))
        waitUntil("both link checks finished") { !data.links.state.value.busy }
    }

    @Test fun outsideSchoolShowsGuidanceAndTheNoteBelowTheNameWithoutSignIn() {
        replies.answer(campusURL) { outside }
        val original = runBlocking { replies.read(HttpRequest(publicURL), Int.MAX_VALUE) }
        val noted = original.body.decodeToString().replace("\"id\":\"status\"", "\"id\":\"status\",\"note\":\"架空の注意\"")
        replies.answer(publicURL) { HttpResponse(200, original.headers, noted.encodeToByteArray()) }
        openLinks()
        val name = compose.onNodeWithText("架空リンク1", useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode()
        val note = compose.onNodeWithText("架空の注意", useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode()
        assertTrue(note.boundsInRoot.top >= name.boundsInRoot.bottom)
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(guidance))
        compose.onNodeWithText(guidance).assertIsDisplayed()
        compose.onNodeWithText(tr("再試行")).assertDoesNotExist()
        assertFalse(data.links.state.value.failed)
        assertNull(onMain { SignInActivity.pending })
        assertTrue(replies.requests.filter { "/v2/links/" in it.url }.all { "Authorization" !in it.headers })
    }

    @Test fun failedCampusCheckAllowsRetryAndAnOutsideCheckKeepsTheSavedRows() {
        replies.answer(campusURL) { HttpResponse(503) }
        openLinks()
        val failure = tr("一覧を取得できませんでした。通信状態を確認して再試行してください。")
        compose.onNodeWithText(failure).assertIsDisplayed()
        compose.onNodeWithText(tr("再試行")).assertIsEnabled()
        val hint = tr("学内限定のリンクを取得できませんでした。")
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(hint))
        compose.onNodeWithText(hint).assertIsDisplayed()
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(tr("再試行")))
        with(SampleData) { replies.addAccountData() }
        tap("再試行")
        waitUntil("campus list saved") { data.database.school.read("links/campus/saved") != null && !data.links.state.value.busy }
        replies.answer("$campusURL/revision") { outside }
        runBlocking { data.links.refresh(force = true) }
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("架空リンク4"))
        compose.onNodeWithText("架空リンク4").assertIsDisplayed()
        compose.onNodeWithText(guidance).assertDoesNotExist()
        compose.onNodeWithText(failure).assertDoesNotExist()
        assertFalse(data.links.state.value.failed)
    }
}
