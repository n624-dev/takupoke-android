package jp.n624.takupoke.android.e2e

import android.app.Activity
import android.app.Instrumentation
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.test.platform.app.InstrumentationRegistry
import jp.n624.takupoke.android.account.SignInActivity
import jp.n624.takupoke.android.testing.*
import jp.n624.takupoke.core.common.HttpRequest
import jp.n624.takupoke.core.common.HttpResponse
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.mapping.MappingError
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class AccountRecoveryTest : ScreenFlow() {
    private val titles = listOf("リンク一覧", "名称データ", "授業時刻", "シラバス")
    private val sources get() = listOf(data.links, data.mappings, data.times, data.syllabus)
    private val revisions = listOf("links-revision", "mapping-revision", "timetable-times-revision", "syllabus-revision")

    private fun rows(status: String) {
        val heights = mutableListOf<Float>()
        for (title in titles) {
            val row = hasText(tr(title)) and hasContentDescription(tr(status))
            compose.await(row, unmerged = false)
            val item = compose.onNode(row).performScrollTo().assertIsDisplayed().assertIsEnabled().assertHasClickAction()
            val height = with(compose.density) { item.fetchSemanticsNode().size.height.toDp().value }
            assertTrue(height >= 47.9f)
            heights += height
        }
        assertTrue(heights.max() - heights.min() <= 8f)
    }

    private fun failSignIn(button: String) {
        val runner = InstrumentationRegistry.getInstrumentation()
        val monitor = runner.addMonitor(SignInActivity::class.java.name, Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null), true)
        try {
            compose.tap(hasText(tr(button)) and isEnabled())
            waitUntil("sign-in request") { monitor.hits == 1 && SignInActivity.pending != null }
            onMain { checkNotNull(SignInActivity.pending).callback.completeExceptionally(MappingError.Authentication()) }
            waitUntil("each selected service reports the error") {
                !data.account.busy.value && sources.all { it.state.value.failed }
            }
            assertNull(onMain { SignInActivity.pending })
        } finally {
            runner.removeMonitor(monitor)
        }
        visible(tr("認証を完了できませんでした。"))
    }

    @Test fun unconfiguredScreensOfferSetupAndFirstAcquisitionRecovery() {
        onMain { data.preferences.setupPresented.value = true }
        launch()
        compose.await(hasText(tr("クラスを選択")))
        compose.onNodeWithText(tr("クラスを選択")).assertIsEnabled().assertHasClickAction()
        compose.tap("tab-timetable")
        compose.await("timetable-class-selection")
        compose.onNodeWithTag("timetable-list").performScrollToNode(hasText(tr("クラスを設定すると時間割を表示します。")))
        compose.tap("tab-links")
        visible(tr("一覧はまだ取得されていません。"))
        compose.tap(hasContentDescription(tr("非表示のリンク")))
        visible(tr("非表示のリンクはありません。"))
        back()
        tap("リンク一覧を取得")
        rows("未取得")
        back()
        replies.offline = true
        runBlocking { data.links.check() }
        compose.await(shows(tr("一覧を取得できませんでした。通信状態を確認して再試行してください。")))
        tap("リンク一覧を取得")
        compose.onNodeWithText(tr("学校アカウントで取得")).performScrollTo().assertIsEnabled()
        replies.offline = false
        compose.tap("tab-settings")
        tap("学校行事")
        visible(tr("未取得"))
        compose.onNodeWithText(tr("学校行事を取得")).performScrollTo().assertIsEnabled()
        back()
        compose.tap("countdown-settings")
        visible(tr("学校行事を選ぶか、日付を入力して予定を追加できます。"))
        compose.tap("countdown-add")
        tap("学校行事を選ぶ")
        visible(tr("行事ID付きの学校行事は未取得です。"))
        back()
        back()
        tap("時間割ファイル")
        for ((id, name) in listOf("timetable" to "通常時間割", "changes" to "時間割変更", "exam" to "試験時間割", "examReturn" to "試験返却時間割")) {
            compose.onNodeWithTag("material-row-$id").performScrollTo().assertIsEnabled()
                .assertContentDescriptionEquals(tr("%@のファイルを選ぶ", tr(name)))
        }
        back()
        tap("初期設定")
        failSignIn("学校アカウントで取得")
        assertTrue(sources.all { it.current == null })
        compose.onAllNodes(shows(tr("保存済みの対応表を使用します。"))).assertCountEquals(0)
        tap("あとで設定")
        compose.await("tab-settings")
    }

    @Test fun updateNoticeOpensSharedAcquisitionAndBothSignInsPreserveSavedData() {
        SampleData.fill(test, documents = false)
        val before = sources.map { it.current }
        for (path in revisions) replies.answer("${SampleData.API}/$path", byteArrayOf(), "\"${SampleData.revision("new$path")}\"")
        launch()
        compose.await("tab-home")
        runBlocking { sources.forEach { it.revision() } }
        compose.await("home-update-notice")
        compose.onNodeWithTag("home-update-notice").assert(shows(tr("名称データ"))).performClick()
        rows("更新あり")
        val warning = tr("%@保存済みの対応表を使用します。", tr("認証を完了できませんでした。"))
        failSignIn("更新を確認")
        visible(warning)
        assertEquals(before, sources.map { it.current })
        back()
        compose.tap("tab-settings")
        tap("リンク・名称・授業時刻")
        failSignIn("更新を確認")
        visible(warning)
        rows("要確認")
        val auth = tr("認証を完了できませんでした。")
        for (title in titles) {
            val row = hasText(tr(title)) and hasContentDescription(tr("要確認"))
            compose.onNode(row).performScrollTo().performTouchInput { click(Offset(width * .75f, center.y)) }
            compose.onNode(row).performScrollTo().assertIsDisplayed().assertHasNoClickAction()
            visible(when (title) {
                "リンク一覧" -> tr("%@ 保存済みの一覧を表示しています。", auth)
                "名称データ" -> warning
                else -> auth
            })
            back()
        }
        assertEquals(before, sources.map { it.current })
        back()
        tap("初期設定")
        failSignIn("更新を確認")
        visible(warning)
        rows("要確認")
        compose.onNodeWithText(tr("次へ")).assertIsDisplayed().assertIsEnabled()
        tap("あとで設定")
        tap("リンク・名称・授業時刻")
        replies.offline = true
        tap("更新を確認")
        waitUntil("revision check fails") { !data.account.busy.value && sources.all { it.state.value.failed } }
        assertEquals(before, sources.map { it.current })
        runBlocking {
            for ((index, source) in sources.withIndex()) {
                val error = runCatching { source.download("sample", SampleData.revision("new" + revisions[index]), replies) }.exceptionOrNull()
                onMain { source.report(checkNotNull(error)) }
            }
        }
        rows("要確認")
        val linkFailure = tr("%@ 保存済みの一覧を表示しています。", tr("一覧を取得できませんでした。通信状態を確認して再試行してください。"))
        visible(linkFailure)
        visible(tr("%@保存済みの対応表を使用します。", tr("名称データを取得できませんでした。")))
        visible(tr("授業時刻を取得できませんでした。"))
        visible(tr("シラバスの科目データを取得できませんでした。"))
        assertEquals(before, sources.map { it.current })
        compose.tap(hasText(tr("授業時刻")) and hasContentDescription(tr("要確認")))
        visible(tr("授業時刻を取得できませんでした。"))
        back()
        back()
        tap("利用中のデータ")
        visible(tr("稼働情報を取得できませんでした。サービスの停止を示すものではありません。"))
        val api = "status-service-9028864"
        compose.onNodeWithTag(api, useUnmergedTree = true).performScrollTo()
            .assert(hasAnyDescendant(hasText(tr("現在の状況は未確認"))))
        compose.tap(api)
        val unchecked = tr("情報を更新できませんでした。現在の状況は未確認です。")
        visible(unchecked)
        assertNull(data.serviceStatus.state.value.cache.snapshot)
        compose.tap("tab-links")
        compose.await(hasText(linkFailure))
        val links = compose.onNode(hasScrollToNodeAction())
        links.performScrollToNode(hasText("架空リンク1"))
        compose.await(hasText("架空リンク1"))
        links.performScrollToNode(hasText(tr("リンク一覧の更新を確認")))
        tap("リンク一覧の更新を確認")
        replies.offline = false
        with(SampleData) { replies.addAccountData() }
        tap("更新を確認")
        waitUntil("all cached revisions confirmed") {
            !data.account.busy.value && sources.all { !it.state.value.failed && !it.state.value.updateAvailable }
        }
        assertEquals(before, sources.map { it.current })
        rows("更新確認済み")
        compose.onNodeWithText(warning).assertDoesNotExist()
        back()
        compose.onAllNodesWithText("架空リンク1").assertCountEquals(1)
        compose.onAllNodes(hasText(linkFailure)).assertCountEquals(0)
        compose.tap("tab-settings")
        compose.await(hasTestTag("status-monitor-current") and hasAnyDescendant(hasText(tr("正常稼働"))))
        compose.onNodeWithText(unchecked).assertDoesNotExist()
        assertFalse(data.serviceStatus.state.value.cache.failed)
    }

    @Test fun invalidArchiveAndFailedWriteKeepInstalledNamesUntilReplacement() {
        SampleData.fill(test, documents = false)
        launch()
        compose.tap("tab-settings")
        tap("リンク・名称・授業時刻")
        compose.tap(hasText(tr("名称データ")) and hasClickAction() and !isToggleable())
        val model = data.mappings
        val before = checkNotNull(model.current)
        val bytes = data.database.school.read("mapping/saved")
        val revision = SampleData.revision("replacement")
        val url = "${SampleData.API}/mappings/current"
        val original = runBlocking { replies.read(HttpRequest(url, emptyMap()), Int.MAX_VALUE) }
        val headers = original.headers + ("x-mapping-revision" to revision)
        fun download() = runBlocking {
            try {
                model.download("sample", revision, replies)
            } catch (failure: MappingError) {
                onMain { model.report(failure) }
            }
        }
        fun retained(reason: String) {
            download()
            visible(tr("%@保存済みの対応表を使用します。", tr(reason)))
            assertEquals(before, model.current)
            assertArrayEquals(bytes, data.database.school.read("mapping/saved"))
        }
        replies.answer(url) { HttpResponse(200, headers, original.body.copyOf(12)) }
        retained("名称データの形式または整合性を確認できませんでした。")
        replies.answer(url) { HttpResponse(200, headers, original.body) }
        rejectWrite("mapping/saved") { retained("名称データを保存できませんでした。") }
        download()
        visible(tr("名称データを更新しました。"))
        assertEquals(revision, model.current?.revision)
        assertEquals(before.rules, model.current?.rules)
        assertFalse(model.state.value.failed)
        assertFalse(bytes.contentEquals(data.database.school.read("mapping/saved")))
    }

    @Test fun brokenLinksAndPreferencesHaveIndependentRecovery() {
        SampleData.fill(test, documents = false)
        val key = "linkPreferences.v1"
        val settings = data.preferences.element(key)
        data.database.school.write("links/saved", byteArrayOf(1))
        onMain { data.preferences.put(key, JsonPrimitive("broken")) }
        reopen()
        launch()
        compose.tap("tab-links")
        val preferences = tr("一覧の設定を読み込めませんでした。保存済みの設定は変更していません。")
        val cache = tr("保存済みの一覧を読み込めませんでした。更新を試してください。")
        compose.await(shows(cache))
        visible(preferences)
        compose.onNodeWithText(tr("リンク一覧を取得")).assertIsEnabled()
        onMain { data.preferences.put(key, settings) }
        tap("一覧の個人設定を再読み込み")
        compose.onNodeWithText(preferences).assertDoesNotExist()
        compose.await(shows(cache))
        runBlocking { data.links.download("sample", SampleData.revision("links-revision"), replies) }
        compose.await(hasText("架空リンク2") and hasContentDescription(tr("お気に入り")), unmerged = false)
        compose.onAllNodes(shows(cache)).assertCountEquals(0)
        assertEquals(setOf("sample-hidden"), data.links.preferences.value.preferences.hiddenIDs)
    }
}
