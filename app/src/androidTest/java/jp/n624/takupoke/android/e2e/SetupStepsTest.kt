package jp.n624.takupoke.android.e2e

import android.content.ContextWrapper
import android.content.Intent
import android.os.Bundle
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import jp.n624.takupoke.android.settings.SetupView
import jp.n624.takupoke.android.shell.Navigator
import jp.n624.takupoke.android.shell.settingsDestinations
import jp.n624.takupoke.android.testing.*
import jp.n624.takupoke.core.common.HttpNetwork
import jp.n624.takupoke.core.common.HttpRequest
import jp.n624.takupoke.core.common.HttpResponse
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.notifications.NotificationBaselineStore
import jp.n624.takupoke.core.notifications.NotificationCategory
import jp.n624.takupoke.core.notifications.NotificationDelivery
import jp.n624.takupoke.core.notifications.ScheduleNotifications
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class SetupStepsTest {
    @get:Rule val compose = createComposeRule()
    private val replies = SampleData.network()
    private val publicUrl = "${SampleData.API}/v2/links/public"
    private val releasePublic = CompletableDeferred<Unit>()
    private val test = TestData(object : HttpNetwork {
        override suspend fun read(request: HttpRequest, maximum: Int): HttpResponse {
            if (request.url == publicUrl) releasePublic.await()
            return replies.read(request, maximum)
        }
    })
    private val data = test.data
    private val opened = mutableListOf<Intent>()

    @After fun close() = test.close()

    private fun show(index: Int, notifications: ScheduleNotifications = data.notifications) {
        onMain { data.preferences.openSetup(index) }
        val destinations = settingsDestinations(data, notifications)
        compose.setContent {
            val context = LocalContext.current
            val browser = remember(context) {
                object : ContextWrapper(context) {
                    override fun startActivity(intent: Intent) { opened += intent }
                    override fun startActivity(intent: Intent, options: Bundle?) { opened += intent }
                }
            }
            AppContent(data) {
                CompositionLocalProvider(LocalContext provides browser) {
                    SetupView(destinations, remember { Navigator() }) { error("Unexpected end of setup") }
                }
            }
        }
    }

    @Test fun oneDriveLoadsThePublicLinkAndRetriesWithoutLeavingSetup() {
        val label = "デンパポータル ファイル一覧"
        fun answer(access: String) {
            replies.answer(
                "${SampleData.API}/v2/links/$access", SampleData.linksJson(access, label), "\"sample\"",
                mapOf("Content-Type" to "application/json", "X-Links-Revision" to SampleData.revision(access)),
            )
        }
        // A matching campus link cannot stand in for the public one.
        answer("campus")
        replies.answer(publicUrl) { HttpResponse(503) }
        show(1)
        val open = tr("学校のファイル一覧を開く")
        val failure = tr("ファイル一覧のリンクを取得できませんでした。")
        compose.await(hasText(tr("一覧を取得中⋯")))
        compose.onNodeWithText(open).assertDoesNotExist()
        compose.onNodeWithText(failure).assertDoesNotExist()
        releasePublic.complete(Unit)
        compose.await(hasText(failure))
        assertEquals(1, replies.requests.count { it.url == publicUrl })
        assertEquals("sample-5", data.links.current?.payload?.categories?.flatMap { it.buttons }?.single { it.label == label }?.id)
        compose.onNodeWithText(open).assertDoesNotExist()
        compose.onNodeWithText(tr("次へ")).assertIsEnabled()
        answer("public")
        compose.tap(hasText(tr("再試行")))
        compose.await(hasText(open))
        assertEquals(2, replies.requests.count { it.url == publicUrl })
        compose.onNodeWithText(failure).assertDoesNotExist()
        compose.onNodeWithText(tr("再試行")).assertDoesNotExist()
        for (mode in listOf("inApp", "external")) {
            onMain { data.preferences.linkOpeningMode.value = mode }
            compose.tap(hasText(open))
            val intent = opened.last()
            assertEquals(Intent.ACTION_VIEW, intent.action)
            assertEquals("https://example.invalid/sample-2", intent.dataString)
            assertEquals(mode == "external", intent.hasCategory(Intent.CATEGORY_BROWSABLE))
            assertEquals(mode == "inApp", intent.hasExtra(CustomTabsIntent.EXTRA_SESSION))
            compose.onNodeWithText("2 / 6").assertIsDisplayed()
        }
        assertEquals(2, opened.size)
    }

    @Test fun refusedPermissionShowsSettingsAndStillAllowsTheLastStep() {
        var requests = 0
        val delivery = object : NotificationDelivery by data.notificationCenter {
            override fun allowed() = false
            override fun allowed(category: NotificationCategory) = false
            override suspend fun requestAuthorization(): Boolean {
                requests++
                return false
            }
        }
        val notifications = ScheduleNotifications(
            delivery, data.preferences, NotificationBaselineStore(data.database.school), data.scope,
            Dispatchers.Main.immediate, Dispatchers.IO,
        )
        show(4, notifications)
        compose.tap(hasText(tr("通知をオンにする")))
        compose.await(hasText(tr("端末で通知が許可されていません。")))
        compose.onNodeWithText("5 / 6").assertIsDisplayed()
        compose.onNodeWithText(tr("通知をオンにする")).assertDoesNotExist()
        compose.onNodeWithText(tr("時間割変更")).assertIsOff()
        compose.onNodeWithText(tr("試験・返却")).assertIsOff()
        compose.onNodeWithText(tr("端末の通知設定を開く")).performScrollTo().assertIsEnabled()
        compose.tap(hasText(tr("次へ")))
        compose.await("events-year")
        compose.onNodeWithText("6 / 6").assertIsDisplayed()
        compose.tap(hasText(tr("戻る")))
        compose.onNodeWithText(tr("時間割変更")).assertIsOff()
        assertEquals(1, requests)
    }
}
