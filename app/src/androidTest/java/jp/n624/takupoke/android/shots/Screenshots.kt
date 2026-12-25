package jp.n624.takupoke.android.shots

import android.os.ParcelFileDescriptor
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.test.platform.app.InstrumentationRegistry
import jp.n624.takupoke.android.shell.applyAppLanguage
import org.junit.Assume.assumeTrue

/**
 * Takes pictures of the emulator's screen for scripts/capture-screenshots.sh. The files lie outside the
 * app's own storage, so they survive a crash of the app. Without the script the scenes are skipped.
 */
class Screenshots(private val compose: ComposeTestRule) {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val arguments = InstrumentationRegistry.getArguments()
    private val variant = arguments.getString("screenshotVariant").orEmpty()
    private val filter = Regex(arguments.getString("screenshotScenes") ?: ".")

    /** Skips the test unless pictures of [scene] are wanted. Call it first in every scene. */
    fun begin(scene: String) {
        assumeTrue(arguments.getString("takupokeScreenshots") == "true" && variant.isNotEmpty())
        assumeTrue(filter.containsMatchIn(scene))
        instrumentation.runOnMainSync { applyAppLanguage(instrumentation.targetContext) }
    }

    /** One picture of what is visible. */
    fun take(name: String) {
        compose.waitForIdle()
        instrumentation.waitForIdleSync()
        // The last frame may still be on its way to the display.
        Thread.sleep(200)
        val output = instrumentation.uiAutomation.executeShellCommand("screencap -p $DIRECTORY/$name-$variant.png")
        ParcelFileDescriptor.AutoCloseInputStream(output).use { it.readBytes() }
    }

    /** The whole screen: `name`, then `name-p2`, `name-p3` … after scrolling down, at most [pages] pictures. */
    fun takeAll(name: String, pages: Int = 5) {
        take(name)
        for (page in 2..pages) {
            if (!scrollDown()) return
            take("$name-p$page")
        }
    }

    /** Scrolls the largest list or page by most of its height. False at its end. */
    private fun scrollDown(): Boolean {
        val node = nodes().maxByOrNull { it.size.width * it.size.height } ?: return false
        val before = node.offset()
        val scroll = node.config[SemanticsActions.ScrollBy].action ?: return false
        compose.runOnUiThread { scroll(0f, node.size.height * 0.8f) }
        compose.waitForIdle()
        val after = nodes().firstOrNull { it.id == node.id }?.offset()
        return after != null && after != before
    }

    private fun nodes() = compose.onAllNodes(scrollsVertically).fetchSemanticsNodes()
    private fun SemanticsNode.offset() = config[SemanticsProperties.VerticalScrollAxisRange].value()

    private companion object {
        const val DIRECTORY = "/data/local/tmp/takupoke-screenshots"
        val scrollsVertically = SemanticsMatcher("scrolls vertically") {
            SemanticsActions.ScrollBy in it.config && SemanticsProperties.VerticalScrollAxisRange in it.config
        }
    }
}
