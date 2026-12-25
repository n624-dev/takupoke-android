package jp.n624.takupoke.android.shots

import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import jp.n624.takupoke.android.settings.AboutView
import jp.n624.takupoke.android.settings.OpenSourceLicensesView
import jp.n624.takupoke.android.settings.UsageHelpTopic
import jp.n624.takupoke.android.settings.UsageHelpTopicView
import jp.n624.takupoke.android.settings.UsageHelpView
import jp.n624.takupoke.android.shell.LocalApplicationData
import jp.n624.takupoke.android.shell.NavigationHost
import jp.n624.takupoke.android.shell.Navigator
import jp.n624.takupoke.android.shell.TakupokeTheme
import jp.n624.takupoke.android.testing.TestData
import org.junit.Rule
import org.junit.Test

/** Screens that need no data. */
class SupportScenes {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val screenshots by lazy { Screenshots(compose) }

    @Test fun about() = TestData().use { test ->
        scene("about") { CompositionLocalProvider(LocalApplicationData provides test.data) { AboutView() } }
    }
    @Test fun help() = scene("help") { UsageHelpView() }
    @Test fun helpStart() = scene("help-start") { UsageHelpTopicView(UsageHelpTopic.gettingStarted) }
    @Test fun helpTimetable() = scene("help-timetable") { UsageHelpTopicView(UsageHelpTopic.timetable) }
    @Test fun helpLinks() = scene("help-links") { UsageHelpTopicView(UsageHelpTopic.links) }
    @Test fun helpUpdates() = scene("help-updates") { UsageHelpTopicView(UsageHelpTopic.updates) }
    @Test fun helpTroubleshooting() = scene("help-troubleshooting") { UsageHelpTopicView(UsageHelpTopic.troubleshooting) }
    @Test fun licenses() = scene("licenses") { OpenSourceLicensesView() }

    private fun scene(name: String, content: @Composable () -> Unit) {
        screenshots.begin(name)
        compose.setContent { TakupokeTheme { NavigationHost(remember { Navigator() }, content) } }
        screenshots.takeAll(name)
    }
}
