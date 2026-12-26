package jp.n624.takupoke.android.pdf

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.viewModelScope
import java.io.File
import jp.n624.takupoke.android.changes.rememberPDFOpener
import jp.n624.takupoke.android.shell.AppNavigation
import jp.n624.takupoke.android.shell.AppTab
import jp.n624.takupoke.android.shell.NavigationHost
import jp.n624.takupoke.android.shell.TakupokeTheme
import jp.n624.takupoke.android.testing.SyntheticPage
import jp.n624.takupoke.android.testing.await
import jp.n624.takupoke.android.testing.syntheticPdf
import jp.n624.takupoke.android.testing.targetContext
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.materials.SavedPDFLease
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class SavedPDFViewTest {
    @get:Rule val compose = createComposeRule()
    private val navigation = AppNavigation()
    private val available = MutableStateFlow(true)
    private val file = File.createTempFile("viewer-", ".pdf", targetContext.cacheDir)

    @After fun close() {
        compose.runOnIdle { navigation.navigator(AppTab.home).popToRoot() }
        file.delete()
    }

    private fun open(vararg pages: SyntheticPage) {
        file.writeBytes(syntheticPdf(*pages))
        compose.setContent {
            TakupokeTheme {
                if (navigation.selected == AppTab.home) {
                    NavigationHost(navigation.navigator(AppTab.home)) {
                        val show = rememberPDFOpener(tr("元のPDF"), navigation.viewModelScope, available)
                        TextButton({ show(file) }) { Text(tr("元のPDF")) }
                    }
                }
            }
        }
        compose.onNodeWithText(tr("元のPDF")).performClick()
        compose.await("saved-pdf-document")
    }

    private fun page(value: String) = SyntheticPage(200.0, 300.0).apply {
        write(value, 20.0, 40.0, step = 8.0, height = 8.0)
    }

    @Test fun extremePageIsReplacedByAWarningAtEveryZoom() {
        open(SyntheticPage(30.0, 10_000.0).apply { write("架空", 2.0, 40.0) })
        val warning = hasText(tr("%lldページ目は縦横比が極端なため、この倍率では表示できません。", 1))
        compose.await(warning)
        compose.onNodeWithText(tr("拡大")).performClick()
        compose.await(warning)
    }

    @Test fun accessibleZoomAndTextUseEachOriginalPageEvenWithoutATable() {
        open(page("架空甲"), page("架空乙"), SyntheticPage(200.0, 300.0))
        compose.onNodeWithText(tr("拡大")).performClick()
        compose.await(hasText("150%"))
        compose.onNodeWithText(tr("縮小")).performClick()
        compose.await(hasText("100%"))
        compose.onNodeWithText(tr("テキスト表示")).performClick()
        compose.await(hasText("架空甲"))
        compose.onNodeWithText(tr("次のページ")).performClick()
        compose.await(hasText(tr("%lldページ目", 2)))
        compose.await(hasText("架空乙"))
        compose.onNodeWithText(tr("次のページ")).performClick()
        compose.await(hasText(tr("このページからテキストを読み取れませんでした。")))
    }

    @Test fun aReplacedOriginalSurvivesTabSwitchUntilItsEntryIsRemoved() {
        open(page("架空"))
        SavedPDFLease.retire(file)
        compose.runOnIdle { navigation.select(AppTab.settings) }
        compose.waitForIdle()
        assertTrue(file.isFile)
        compose.runOnIdle { navigation.select(AppTab.home) }
        compose.await("saved-pdf-document")
        compose.runOnIdle { navigation.select(AppTab.home) }
        assertFalse(file.exists())
    }

    @Test fun removingTheSelectionReleasesEvenAHiddenViewer() {
        open(page("架空"))
        compose.runOnIdle { navigation.select(AppTab.settings) }
        compose.waitForIdle()
        SavedPDFLease.retire(file)
        assertTrue(file.isFile)
        compose.runOnIdle { available.value = false }
        compose.waitForIdle()
        assertFalse(file.exists())
    }
}
