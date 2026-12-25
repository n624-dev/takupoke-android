package jp.n624.takupoke.android.settings

import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import jp.n624.takupoke.android.shell.FormScreen
import jp.n624.takupoke.android.shell.InlineWarning
import jp.n624.takupoke.android.shell.LocalNavigator
import jp.n624.takupoke.android.shell.NavigationRow
import jp.n624.takupoke.android.shell.Section
import jp.n624.takupoke.core.l10n.tr

/** The libraries in the Android app. Each text is the asset `license-<name>.txt`. */
@Suppress("EnumEntryName")
internal enum class OpenSourceLicense(val title: String) {
    androidx("AndroidX"),
    kotlin("Kotlin / kotlinx"),
    okhttp("OkHttp"),
    okio("Okio"),
    pdfbox("PdfBox-Android"),
    bouncycastle("Bouncy Castle");

    val asset: String get() = "license-$name.txt"
}

@Composable
fun OpenSourceLicensesView() {
    val navigator = LocalNavigator.current
    FormScreen(tr("オープンソースライセンス")) {
        Section {
            OpenSourceLicense.entries.forEach { license ->
                NavigationRow(license.title) {
                    navigator.push("settings/license") { OpenSourceLicenseText(license) }
                }
            }
        }
    }
}

@Composable
private fun OpenSourceLicenseText(license: OpenSourceLicense) {
    val context = LocalContext.current
    val text = remember(license) { assetText(context, license.asset) }
    FormScreen(license.title) {
        if (text == null) InlineWarning(tr("ライセンス情報を読み取れません。"))
        else SelectionContainer { Text(text, style = MaterialTheme.typography.bodySmall) }
    }
}
