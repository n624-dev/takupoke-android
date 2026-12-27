package jp.n624.takupoke.android.status

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import java.time.LocalDate
import jp.n624.takupoke.android.shell.TakupokeTheme
import jp.n624.takupoke.android.testing.ScreenSize
import jp.n624.takupoke.core.l10n.AppLanguage
import jp.n624.takupoke.core.l10n.L10n
import jp.n624.takupoke.core.status.ServiceStatusSnapshot.Day
import jp.n624.takupoke.core.status.ServiceStatusSnapshot.State
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ServiceHistoryTest {
    @get:Rule val compose = createComposeRule()
    private val language = L10n.language
    private val first = Day(LocalDate.of(2032, 4, 1), State.downtime, 3661.0, null)
    private val second = Day(first.date.plusDays(1), State.maintenance, null, 120.0)

    @After fun restoreLanguage() {
        L10n.language = language
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun adjacentDaysSwitchInPlaceAndLargeTextUsesASheetOnNarrowScreens() {
        val selection = HistorySelection()
        val scale = mutableStateOf(1f)
        L10n.language = AppLanguage.JAPANESE
        compose.setContent {
            ScreenSize(DpSize(390.dp, 844.dp)) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(scale.value)) {
                    TakupokeTheme {
                        Box(Modifier.closesOnTouch(selection)) { ServiceHistoryGrid(listOf(first, second), selection) }
                    }
                }
            }
        }
        fun day(value: Day) = compose.onNodeWithTag("status-monitor-day-${value.id}")
        fun detail(value: Day) = hasTestTag("status-monitor-day-detail-${value.id}")
        repeat(3) {
            for (selected in listOf(second, first)) {
                day(selected).assertIsDisplayed().performClick().assertIsSelected()
                val other = if (selected == first) second else first
                compose.onNode(detail(selected) and hasAnyAncestor(isPopup())).assertIsDisplayed()
                compose.onNode(detail(other)).assertDoesNotExist()
                day(other).assertIsDisplayed()
            }
        }
        compose.onNodeWithText("2032年4月1日（木）", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("停止時間  1時間1分1秒", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("メンテナンス時間  0秒", useUnmergedTree = true).assertIsDisplayed()
        day(first).performClick()
        compose.onNode(detail(first)).assertDoesNotExist()
        scale.value = 2f
        day(second).performClick()
        compose.onNode(detail(second) and hasAnyAncestor(isDialog())).assertIsDisplayed()
        compose.onNodeWithText("2032年4月2日（金）", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("停止時間  0秒", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("メンテナンス時間  2分", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test fun touchingOutsideOrRemovingTheOpenDayClosesIt() {
        val selection = HistorySelection()
        selection.touchDown()
        selection.tap(second)
        assertEquals(second, selection.day)
        selection.touchDown()
        assertEquals(null, selection.day)
        selection.tap(second)
        assertEquals(null, selection.day)
        selection.hover(first)
        selection.keepOnly(listOf(second))
        assertEquals(null, selection.day)
    }
}
