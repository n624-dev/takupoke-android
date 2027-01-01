package jp.n624.takupoke.android.testing

import android.content.Context
import android.content.Intent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import jp.n624.takupoke.android.AppStartup
import jp.n624.takupoke.android.MainActivity
import jp.n624.takupoke.android.TakupokeApplication
import jp.n624.takupoke.core.l10n.tr

val targetContext: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

/** The real activity on the data of [test]; the application gets its own data back afterwards. */
class LaunchedApp(test: TestData, intent: Intent? = null) : AutoCloseable {
    private val application = targetContext.applicationContext as TakupokeApplication
    private val previous = application.startup
    val scenario: ActivityScenario<MainActivity>

    init {
        onMain {
            application.startup = AppStartup(test.data.scope, { test.data.preferences }, { test.data.reminders }) { _, _ -> test.data }
        }
        scenario = ActivityScenario.launch(intent ?: Intent(targetContext, MainActivity::class.java))
    }

    override fun close() {
        scenario.close()
        onMain { application.startup = previous }
    }
}

/** A text or a description that contains [text]. */
fun shows(text: String): SemanticsMatcher = hasText(text, substring = true) or hasContentDescription(text, substring = true)

fun ComposeTestRule.await(matcher: SemanticsMatcher, seconds: Int = 20, unmerged: Boolean = true) {
    val end = System.nanoTime() + seconds * 1_000_000_000L
    while (onAllNodes(matcher, useUnmergedTree = unmerged).fetchSemanticsNodes().isEmpty()) {
        if (System.nanoTime() > end) throw AssertionError("Missing: ${matcher.description}. Shown: ${shownTexts()}")
        Thread.sleep(50)
        waitForIdle()
    }
}

/** What a failed test saw; all data in the tests is made up. */
private fun ComposeTestRule.shownTexts(): List<String> =
    onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true).fetchSemanticsNodes()
        .flatMap { node -> node.config[SemanticsProperties.Text].map { it.text } }

fun ComposeTestRule.await(tag: String) = await(hasTestTag(tag))

/** Scrolls the lazy list [list] until [matcher] is composed, unless a wide screen shows it beside the list. */
fun ComposeTestRule.scrollList(list: String, matcher: SemanticsMatcher) {
    val lists = onAllNodes(hasTestTag(list) and hasScrollToNodeAction())
    val beside = onAllNodes(matcher and !hasAnyAncestor(hasTestTag(list))).fetchSemanticsNodes().isNotEmpty()
    if (!beside && lists.fetchSemanticsNodes().isNotEmpty()) lists.onFirst().performScrollToNode(matcher)
}

fun ComposeTestRule.tap(matcher: SemanticsMatcher) {
    await(matcher, unmerged = false)
    val node = onAllNodes(matcher).onFirst()
    // Fixed controls such as the tab bar have nothing to scroll.
    runCatching { node.performScrollTo() }
    // That scrolls only the nearest container, which is the horizontal one for a card of the week.
    // A prepared item outside the list reports the top of the list as its place. The first scroll places it.
    repeat(2) { scrollToMiddle(node.fetchSemanticsNode()) }
    // The middle of the visible part. Touch positions count from there and not from the hidden edge.
    node.performTouchInput { click() }
    waitForIdle()
}

/** Moves [node] to the middle of the vertical list around it, as far as the list scrolls. */
private fun ComposeTestRule.scrollToMiddle(node: SemanticsNode) {
    val list = generateSequence(node.parent) { it.parent }.firstOrNull {
        SemanticsActions.ScrollBy in it.config && SemanticsProperties.VerticalScrollAxisRange in it.config
    } ?: return
    val distance = node.positionInRoot.y + node.size.height / 2f - list.boundsInRoot.center.y
    runOnUiThread { list.config[SemanticsActions.ScrollBy].action?.invoke(0f, distance) }
    waitForIdle()
}

fun ComposeTestRule.tap(tag: String) = tap(hasTestTag(tag))

/** Opens the links of the Study tab. They stay open there while another tab is shown. */
fun ComposeTestRule.openLinks() {
    val entry = hasTestTag("study-links")
    val list = hasContentDescription(tr("非表示のリンク"))
    tap("tab-study")
    await(entry or list)
    if (onAllNodes(entry).fetchSemanticsNodes().isNotEmpty()) tap(entry)
    await(list)
}
