package jp.n624.takupoke.android.settings

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import jp.n624.takupoke.android.BuildConfig
import jp.n624.takupoke.android.shell.ButtonRow
import jp.n624.takupoke.android.shell.FormScreen
import jp.n624.takupoke.android.shell.InlineWarning
import jp.n624.takupoke.android.shell.LabeledContent
import jp.n624.takupoke.android.shell.ListRow
import jp.n624.takupoke.android.shell.LoadingRow
import jp.n624.takupoke.android.shell.LocalApplicationData
import jp.n624.takupoke.android.shell.LocalNavigator
import jp.n624.takupoke.android.shell.NavigationRow
import jp.n624.takupoke.android.shell.Section
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.settings.AppRelease
import jp.n624.takupoke.core.settings.AppUpdateModel
import kotlinx.coroutines.launch

@Composable
fun AboutView() {
    val context = LocalContext.current
    val navigator = LocalNavigator.current
    var failedToOpen by remember { mutableStateOf(false) }
    fun open(action: Context.() -> Unit) {
        failedToOpen = try {
            context.action()
            false
        } catch (_: ActivityNotFoundException) {
            true
        }
    }

    FormScreen(tr("このアプリについて")) {
        Section(tr("アプリ情報")) {
            ListRow { Text(tr("香川高専詫間キャンパスの学生向けに個人が開発・運営する非公式アプリです。")) }
            LabeledContent(tr("バージョン"), BuildConfig.VERSION_NAME)
            LabeledContent(tr("ビルド"), BuildConfig.VERSION_CODE.toString())
        }
        AppUpdateSection(openPage = { url -> open { openBrowser(url) } })
        Section(tr("規約・プライバシー")) {
            LegalDocument.entries.forEach { document ->
                NavigationRow(document.title) { navigator.push("settings/legal") { LegalDocumentView(document) } }
            }
            ButtonRow(tr("たくにんの利用規約")) { open { openInApp("https://takuma-gakunin.n624.jp/terms") } }
            ButtonRow(tr("たくにんのプライバシーポリシー")) { open { openInApp("https://takuma-gakunin.n624.jp/privacy") } }
        }
        Section(tr("ライセンス")) {
            NavigationRow(tr("オープンソースライセンス")) { navigator.push("settings/licenses") { OpenSourceLicensesView() } }
        }
        Section(tr("問い合わせ・配布")) {
            ButtonRow(tr("ソースコード")) { open { openBrowser(AppRelease.PROJECT_URL) } }
            ButtonRow(tr("問い合わせ")) { open { startActivity(Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:takupoke@n624.jp"))) } }
            ButtonRow(tr("配布ページのURLを共有")) { open { share(AppRelease.LATEST_PAGE_URL) } }
            if (failedToOpen) ListRow { InlineWarning(tr("開けるアプリが見つかりませんでした。")) }
        }
    }
}

@Composable
private fun AppUpdateSection(openPage: (String) -> Unit) {
    val network = LocalApplicationData.current.network
    val model = remember(network) { AppUpdateModel(BuildConfig.VERSION_NAME, network) }
    val state by model.state.collectAsState()
    val scope = rememberCoroutineScope()
    val announced = Modifier.semantics { liveRegion = LiveRegionMode.Polite }

    Section(tr("アプリの更新")) {
        when (val current = state) {
            AppUpdateModel.State.Unchecked -> {}
            AppUpdateModel.State.Checking -> LoadingRow(tr("確認中⋯"))
            AppUpdateModel.State.Latest -> ListRow(announced) { Text(tr("最新のバージョンです。")) }
            AppUpdateModel.State.NotPublished -> ListRow(announced) { Text(tr("配布中のバージョンはまだありません。")) }
            AppUpdateModel.State.Failed -> ListRow(announced) {
                InlineWarning(tr("アプリの更新を確認できませんでした。通信状態を確認して再試行してください。"))
            }
            is AppUpdateModel.State.Available -> {
                ListRow(announced) { Text(tr("新しいバージョン%@があります。配布ページからAPKをダウンロードしてください。", current.release.version)) }
                ButtonRow(tr("配布ページを開く")) { openPage(current.release.pageUrl) }
            }
        }
        ButtonRow(tr("アプリの更新を確認"), enabled = state != AppUpdateModel.State.Checking) { scope.launch { model.check() } }
    }
}

private fun Context.openBrowser(url: String) = startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))

private fun Context.openInApp(url: String) = CustomTabsIntent.Builder().build().launchUrl(this, Uri.parse(url))

private fun Context.share(text: String) = startActivity(
    Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), null)
)
