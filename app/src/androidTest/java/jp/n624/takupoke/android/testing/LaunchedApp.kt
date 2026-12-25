package jp.n624.takupoke.android.testing

import android.content.Context
import android.content.Intent
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import jp.n624.takupoke.android.MainActivity
import jp.n624.takupoke.android.TakupokeApplication

val targetContext: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

/** The real activity on the data of [test]; the application gets its own data back afterwards. */
class LaunchedApp(test: TestData, intent: Intent? = null) : AutoCloseable {
    private val application = targetContext.applicationContext as TakupokeApplication
    private val previous = application.data
    val scenario: ActivityScenario<MainActivity>

    init {
        application.data = test.data
        scenario = ActivityScenario.launch(intent ?: Intent(targetContext, MainActivity::class.java))
    }

    override fun close() {
        scenario.close()
        application.data = previous
    }
}

/** A text or a description that contains [text]. */
fun shows(text: String): SemanticsMatcher = hasText(text, substring = true) or hasContentDescription(text, substring = true)

fun ComposeTestRule.await(matcher: SemanticsMatcher, seconds: Int = 20, unmerged: Boolean = true) =
    waitUntil("Missing: ${matcher.description}", seconds * 1000L) {
        onAllNodes(matcher, useUnmergedTree = unmerged).fetchSemanticsNodes().isNotEmpty()
    }

fun ComposeTestRule.await(tag: String) = await(hasTestTag(tag))

/** Scrolls the lazy list [list] until [matcher] is composed, if such a list is on the screen. */
fun ComposeTestRule.scrollList(list: String, matcher: SemanticsMatcher) {
    val lists = onAllNodes(hasTestTag(list) and hasScrollToNodeAction())
    if (lists.fetchSemanticsNodes().isNotEmpty()) lists.onFirst().performScrollToNode(matcher)
}

fun ComposeTestRule.tap(matcher: SemanticsMatcher) {
    await(matcher, unmerged = false)
    val node = onAllNodes(matcher).onFirst()
    // Fixed controls such as the tab bar have nothing to scroll.
    runCatching { node.performScrollTo() }
    node.performClick()
    waitForIdle()
}

fun ComposeTestRule.tap(tag: String) = tap(hasTestTag(tag))
