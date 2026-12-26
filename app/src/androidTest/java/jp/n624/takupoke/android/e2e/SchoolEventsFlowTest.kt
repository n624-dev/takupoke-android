package jp.n624.takupoke.android.e2e

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import java.io.File
import jp.n624.takupoke.android.testing.LaunchedApp
import jp.n624.takupoke.android.testing.SampleData
import jp.n624.takupoke.android.testing.ScriptedNetwork
import jp.n624.takupoke.android.testing.SampleData.addEvents
import jp.n624.takupoke.android.testing.TestData
import jp.n624.takupoke.android.testing.await
import jp.n624.takupoke.android.testing.fill
import jp.n624.takupoke.android.testing.onMain
import jp.n624.takupoke.android.testing.tap
import jp.n624.takupoke.core.common.HttpNetwork
import jp.n624.takupoke.core.common.HttpRequest
import jp.n624.takupoke.core.common.HttpResponse
import jp.n624.takupoke.core.common.schoolYear
import jp.n624.takupoke.core.l10n.tr
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class SchoolEventsFlowTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val year = SampleData.today.schoolYear
    private val replies: ScriptedNetwork = SampleData.network()
    @Volatile private var blockDownload = false
    private val network: HttpNetwork = object : HttpNetwork {
        override suspend fun read(request: HttpRequest, maximum: Int): HttpResponse {
            if (blockDownload && "/events?" in request.url) awaitCancellation()
            return replies.read(request, maximum)
        }
    }

    private fun events(saved: Boolean, check: (TestData) -> Unit) {
        TestData(network).use { test ->
            if (saved) {
                replies.addEvents(year, "架空保存済み行事A")
                SampleData.fill(test, documents = false)
            } else {
                onMain { test.data.preferences.setupPresented.value = true }
            }
            LaunchedApp(test).use {
                compose.tap("tab-settings")
                compose.tap("settings-school-events")
                ready(saved)
                check(test)
            }
        }
    }

    private fun ready(saved: Boolean) {
        val title = tr(if (saved) "学校行事の更新を確認" else "学校行事を取得")
        compose.await(hasTestTag("events-fetch") and hasText(title) and isEnabled(), unmerged = false)
    }

    private fun verify(test: TestData, name: String) {
        val payload = test.data.schoolEvents.saved.getValue(year).payload
        assertEquals(year, payload.schoolYear)
        assertEquals(
            listOf(name, "月曜日授業", "架空試験期間", "架空試験返却", "架空始業行事").sorted(),
            payload.events.map { it.title }.sorted(),
        )
        compose.tap(hasContentDescription(tr("%@年度の学校行事の詳細を見る", year.toString())))
        compose.onNodeWithTag("events-result").performScrollToNode(hasText(name))
        compose.onNode(hasText(name)).assertIsDisplayed()
    }

    private val failure get() = hasText(tr("学校行事を取得できませんでした。通信状態を確認して再試行してください。"))

    @Test fun firstDownloadCanRecoverAfterConnectionFailure() = events(saved = false) { test ->
        compose.onNode(hasText(tr("未取得"))).assertExists()
        replies.offline = true
        compose.tap("events-fetch")
        compose.await(failure)
        ready(false)
        assertNull(test.data.schoolEvents.saved[year])
        replies.addEvents(year, "架空再取得行事B")
        replies.offline = false
        compose.tap("events-fetch")
        ready(true)
        compose.onNode(failure).assertDoesNotExist()
        verify(test, "架空再取得行事B")
    }

    @Test fun failedCheckKeepsTheSavedResultAvailable() = events(saved = true) { test ->
        val before = test.data.schoolEvents.saved.getValue(year).payload
        replies.offline = true
        compose.tap("events-fetch")
        compose.await(failure)
        ready(true)
        assertEquals(before, test.data.schoolEvents.saved.getValue(year).payload)
        verify(test, "架空保存済み行事A")
    }

    @Test fun cancellingAnUpdateReleasesTheButtonAndKeepsTheSavedEvents() = events(saved = true) { test ->
        blockDownload = true
        compose.tap("events-fetch")
        val loading = hasText(tr("学校行事を取得中⋯"))
        compose.await(loading)
        compose.onNodeWithTag("events-fetch").assertIsNotEnabled()
        compose.tap(hasText(tr("中止")))
        val cancelled = hasText(tr("学校行事の取得を中止しました。"))
        compose.await(cancelled)
        ready(true)
        compose.onNode(loading).assertDoesNotExist()
        blockDownload = false
        compose.tap("events-fetch")
        compose.await("events-check-result")
        compose.onNode(cancelled).assertDoesNotExist()
        compose.onNodeWithTag("events-fetch").assertIsEnabled()
        verify(test, "架空保存済み行事A")
    }

    @Test fun damagedYearRequiresExplicitRepairAndDoesNotHideTheHealthyYear() {
        val prior = year - 1
        replies.addEvents(prior)
        val initial = TestData(network)
        val restored = try {
            SampleData.fill(initial, documents = false)
            val damaged = File(initial.context.noBackupFilesDir, "SchoolEventsAPI/events-$prior.json")
            damaged.writeText("{broken")
            initial.relaunched()
        } catch (error: Throwable) {
            initial.close()
            throw error
        }
        restored.use { test ->
            val model = test.data.schoolEvents
            val folder = File(test.context.noBackupFilesDir, "SchoolEventsAPI")
            val current = File(folder, "events-$year.json").readBytes()
            val damaged = File(folder, "events-$prior.json")
            LaunchedApp(test).use {
                compose.tap("tab-settings")
                compose.tap("settings-school-events")
                ready(true)
                val warning = hasText(tr(
                    "%@年度の保存済み学校行事を読み取れません。正常な年度の結果は表示しています。該当年度を再取得してください。端末内の結果は削除していません。",
                    prior.toString(),
                ))
                compose.await(warning)
                assertEquals(setOf(year), model.saved.keys)
                assertEquals(setOf(prior), model.failedCacheYears)
                assertEquals("{broken", damaged.readText())
                compose.onNodeWithTag("events-year").performTextReplacement(prior.toString())
                compose.await(hasText(tr("再取得が必要")))
                compose.onNode(hasText(tr("未取得"))).assertDoesNotExist()
                compose.tap(hasText(tr("学校行事を再取得")))
                ready(true)
                compose.onNode(warning).assertDoesNotExist()
                assertEquals(emptySet<Int>(), model.failedCacheYears)
                assertEquals(setOf(prior, year), model.saved.keys)
                assertEquals(listOf("架空始業行事"), model.saved.getValue(prior).payload.events.map { it.title })
                assertArrayEquals(current, File(folder, "events-$year.json").readBytes())
                compose.onNodeWithTag("events-year").performTextReplacement(year.toString())
                verify(test, "架空学校行事")
            }
        }
    }

    @Test fun unavailableSourceCheckKeepsAllEventsAndExplainsTheUnverifiedResult() = events(saved = true) { test ->
        val model = test.data.schoolEvents
        val before = model.saved.getValue(year).payload
        replies.answer("${SampleData.API}/events/source-status?schoolYear=$year&format=v2") { HttpResponse(503) }
        compose.tap("events-fetch")
        compose.waitUntil(10_000) { year in model.sourceErrors && !model.busy }
        val warning = tr("%@後で自動確認します。保存済みの結果を表示しています。", tr("元PDFの状態を確認できません。"))
        assertEquals(warning, model.sourceErrors.getValue(year))
        assertEquals(before, model.saved.getValue(year).payload)
        ready(true)
        compose.tap(hasContentDescription(tr("%@年度の学校行事の詳細を見る", year.toString())))
        val list = compose.onNodeWithTag("events-result")
        list.performScrollToNode(hasText(warning))
        compose.onNode(hasText(warning)).assertIsDisplayed()
        list.performScrollToNode(hasText("架空保存済み行事A"))
        compose.onNode(hasText("架空保存済み行事A")).assertIsDisplayed()
    }

    @Test fun failedSaveDoesNotPublishAnUnsavedYear() = events(saved = false) { test ->
        val target = File(test.context.noBackupFilesDir, "SchoolEventsAPI/events-$year.json")
        assertTrue(target.mkdirs())
        compose.tap("events-fetch")
        val warning = hasText(tr("学校行事を保存できませんでした。端末の空き容量を確認して再試行してください。"))
        compose.await(warning)
        ready(false)
        assertNull(test.data.schoolEvents.saved[year])
        assertTrue(target.delete())
        replies.addEvents(year, "架空再取得行事B")
        compose.tap("events-fetch")
        ready(true)
        compose.onNode(warning).assertDoesNotExist()
        assertTrue(target.isFile)
        verify(test, "架空再取得行事B")
    }
}
