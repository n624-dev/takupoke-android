package jp.n624.takupoke.android.shell

import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import jp.n624.takupoke.android.MainActivity
import jp.n624.takupoke.android.TakupokeApplication
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** The real start of the app, without a network and with nothing selected. */
class LaunchTest {
    private val application =
        InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as TakupokeApplication

    @Before fun skipSetup() {
        val data = runBlocking { checkNotNull(application.startup.awaitData()) }
        data.preferences.setupPresented.value = true
    }

    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun everyTabOpensAndSurvivesRecreation() {
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("tab-home").fetchSemanticsNodes().isNotEmpty() }
        for (tab in listOf("links", "timetable", "settings")) {
            compose.onNodeWithTag("tab-$tab").performClick()
            compose.waitForIdle()
            compose.onNodeWithTag("tab-$tab").assertIsSelected()
        }
        compose.activityRule.scenario.recreate()
        compose.waitUntil(20_000) { compose.onAllNodes(hasTestTag("tab-settings")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("tab-settings").assertIsSelected()
        compose.onNodeWithTag("tab-home").performClick()
        compose.onNodeWithTag("home").assertExists()
    }
}
