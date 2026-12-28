package jp.n624.takupoke.android.e2e

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import java.time.Instant
import jp.n624.takupoke.android.shell.ApplicationState
import jp.n624.takupoke.android.shell.NavigationHost
import jp.n624.takupoke.android.shell.Navigator
import jp.n624.takupoke.android.status.AppStatusView
import jp.n624.takupoke.android.testing.*
import jp.n624.takupoke.android.materials.MaterialDocumentPickerHost
import jp.n624.takupoke.core.common.*
import jp.n624.takupoke.core.l10n.AppLanguage
import jp.n624.takupoke.core.l10n.L10n
import jp.n624.takupoke.core.materials.FileOperationState
import jp.n624.takupoke.core.materials.MaterialsModelState
import jp.n624.takupoke.core.status.MonitoredService
import jp.n624.takupoke.core.status.NetworkPathState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class StatusEvidenceTest {
    @get:Rule val compose = createComposeRule()
    private val language = L10n.language
    private val replies = SampleData.network()
    private val test = TestData(replies)
    private val data = test.data
    private val year = SampleData.today.schoolYear
    private val navigator = Navigator()

    @After fun close() {
        test.close()
        L10n.language = language
    }

    private fun show() {
        L10n.language = AppLanguage.JAPANESE
        SampleData.fill(test, documents = false)
        compose.setContent {
            AppContent(data) {
                MaterialDocumentPickerHost(selected = data::selectDocument) {
                    NavigationHost(navigator) { AppStatusView() }
                }
            }
        }
    }

    private fun row(id: String) = compose.onNodeWithTag("status-$id").performScrollTo().assertIsDisplayed()
    private fun label(id: String, text: String) {
        val child = hasText(text) and hasAnyAncestor(hasTestTag("status-$id"))
        compose.await(child)
        compose.onNode(child, true).performScrollTo().assertIsDisplayed()
    }
    private fun back() = compose.onNodeWithContentDescription("戻る").performClick()

    @Test fun monitorCheckAndDeviceDetailsKeepPerFeatureExpiry() {
        replies.answer("${SampleData.API}/status") {
            val now = Instant.now()
            val features = listOf("events", "links", "mappings", "timetable-times").joinToString(",") { id ->
                val end = if (id == "events") now.minusSeconds(1) else now.plusSeconds(300)
                """{"id":"$id","state":"ok","checkedAt":"${now.minusSeconds(30)}","validUntil":"$end"}"""
            }
            val body = """{"schemaVersion":1,"service":"takupoke-api","checkedAt":"${now.minusSeconds(30)}",
                "validUntil":"${now.plusSeconds(300)}","features":[$features]}"""
            HttpResponse(200, mapOf("Content-Type" to "application/json"), body.encodeToByteArray())
        }
        show()
        row("check").assertIsEnabled().performClick()
        compose.waitUntil(10_000) { data.appStatus.check.state.value.finishedAt != null }
        val result = data.appStatus.check.state.value
        row("check-result").assert(hasText("${JapaneseDateDisplay.dateTime(result.finishedAt!!)}に完了"))
        label("links", "更新確認済み")
        row("links").performClick()
        compose.onAllNodesWithText("最終取得").assertCountEquals(2)
        compose.onAllNodesWithText("件数").assertCountEquals(2)
        back()
        row("files").performClick()
        for (id in listOf("timetable", "changes", "exam", "examReturn")) compose.onNodeWithTag("material-row-$id").assertExists()
        back()
        for (service in MonitoredService.entries) row("service-${service.id}").assertIsEnabled()
        row("service-${MonitoredService.api.id}").performClick()
        for ((id, state) in mapOf("events" to "未確認", "links" to "利用可能", "timetable-times" to "利用可能")) {
            label("functional-$id", state)
            compose.onNode(hasText("最終確認：", substring = true) and hasAnyAncestor(hasTestTag("status-functional-$id")), true).assertExists()
        }
        compose.onNodeWithTag("status-functional-mappings").assertDoesNotExist()
        compose.onNodeWithText("99.870%").performScrollTo().assertIsDisplayed()
        val day = SampleData.today.minusDays(6)
        row("monitor-day-$day").performClick()
        compose.await("status-monitor-day-detail-$day")
        compose.onNodeWithText("停止時間  ${JapaneseDateDisplay.duration(360.0)}", useUnmergedTree = true).assertIsDisplayed()
        row("monitor-day-$day").performClick()
        back()
        row("background-refresh").performClick()
        for (text in listOf("最後に依頼", "最後に受付", "現在の予約", "最後に実行", "最後に完了", "実行結果")) {
            compose.onNodeWithText(text).performScrollTo().assertIsDisplayed()
        }
        back()
        row("diagnostics").performClick()
        compose.onNodeWithText("ファイル更新の記録をコピー").performScrollTo().assertIsEnabled()
    }

    @Test fun failedRevisionKeepsEverySavedPeriod() {
        replies.forget("${SampleData.API}/timetable-times-revision")
        show()
        row("check").performClick()
        compose.waitUntil(10_000) { data.appStatus.check.state.value.finishedAt != null }
        label("times", "要確認")
        row("times").performClick()
        compose.onNodeWithText("授業時刻の更新を確認できませんでした。").assertIsDisplayed()
        compose.onNode(hasText("授業時刻") and hasContentDescription("要確認")).assertExists()
        val list = compose.onNode(hasScrollToIndexAction())
        list.performScrollToNode(hasText("40件"))
        val days = requireNotNull(data.times.current).data.days
        assertEquals((0L..4L).map { SampleData.monday.plusDays(it).toString() }, days.map { it.date })
        for ((index, day) in days.withIndex()) {
            list.performScrollToIndex(index + 2)
            compose.onNodeWithText(JapaneseDateDisplay.full(day.date)).assertExists()
            assertEquals((1..8).toList(), day.periods.map { it.period })
            for (period in day.periods) {
                val start = (7 + period.period).toString().padStart(2, '0') + ":51"
                val end = (8 + period.period).toString().padStart(2, '0') + ":36"
                assertEquals(start to end, period.start to period.end)
                compose.onAllNodes(hasText("${period.period}限") and hasText("$start〜$end")).onFirst().assertExists()
            }
        }
    }

    @Test fun publisherMismatchRetainsEventsAcrossStatusAndDataRoutes() {
        val url = "${SampleData.API}/events/source-status?schoolYear=$year&format=v2"
        val original = SampleData.network()
        replies.answer(url) { request ->
            val response = runBlocking { original.read(request, 100_000) }
            HttpResponse(response.statusCode, response.headers, response.body.decodeToString()
                .replace("\"matched\"", "\"source_differs\"").encodeToByteArray())
        }
        show()
        val warning = "学校の元PDFと配信データに差異があるため、配信元の更新待ちです。端末で再取得しても解消しません。"
        label("events", "更新待ち")
        row("events").performClick()
        label("events-detail", "更新待ち")
        label("events-detail", warning)
        label("events-review", "行事の内容レビュー")
        label("events-revision", "端末に保存した行事")
        compose.onNodeWithText("学校行事を開く").performScrollTo().performClick()
        compose.onNode(hasText("更新状況") and hasText("更新待ち")).assertExists()
        compose.onNodeWithText(warning, substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("詳細を見る").performScrollTo().performClick()
        compose.onNodeWithTag("events-result").performScrollToNode(shows("架空学校行事"))
        compose.onNode(shows("架空学校行事")).assertIsDisplayed()
        assertEquals(5, data.schoolEvents.saved.getValue(year).payload.identifiedEvents!!.size)
    }

    // Replace the device observations in this isolated instance only.
    @Suppress("UNCHECKED_CAST")
    private fun <T> observations(owner: Any) = owner.javaClass.getDeclaredField("mutableState")
        .apply { isAccessible = true }.get(owner) as MutableStateFlow<T>

    @Test fun offlineDeviceAndUnreadableFilesAppearInBothDiagnostics() {
        show()
        compose.runOnIdle {
            val device = observations<ApplicationState>(data)
            device.value = device.value.copy(networkPath = NetworkPathState.unsatisfied)
            val files = observations<MaterialsModelState>(data.materials)
            files.value = files.value.copy(operation = FileOperationState(failed = true))
        }
        for (section in listOf("device", "diagnostics")) {
            if (section == "diagnostics") row("diagnostics").performClick()
            label("$section-network", "ネットワーク接続なし")
            label("$section-network", "端末の接続状況です。APIの応答を保証するものではありません。")
            label("$section-storage", "ローカル保存データ")
            label("$section-storage", "保存データを読み込めません")
        }
    }
}
