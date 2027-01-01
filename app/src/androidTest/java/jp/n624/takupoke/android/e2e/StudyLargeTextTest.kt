package jp.n624.takupoke.android.e2e

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import jp.n624.takupoke.android.shell.AppNavigation
import jp.n624.takupoke.android.shell.ContentView
import jp.n624.takupoke.android.testing.*
import jp.n624.takupoke.core.l10n.tr
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** The Study tab and the syllabus pages on a small screen with the largest text. */
class StudyLargeTextTest {
    @get:Rule val compose = createComposeRule()
    private val test = TestData(SampleData.network())
    private val scale = mutableStateOf(2f)

    @After fun close() = test.close()

    @OptIn(ExperimentalTestApi::class)
    private fun open(classes: String) {
        SampleData.fill(test, documents = false)
        onMain { test.data.preferences.timetableSelectedClasses.value = classes }
        val navigation = AppNavigation()
        compose.setContent {
            ScreenSize(DpSize(360.dp, 640.dp)) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(scale.value)) {
                    Box(Modifier.fillMaxSize().testTag("screen")) { AppContent(test.data) { ContentView(navigation) } }
                }
            }
        }
        compose.tap("tab-study")
    }

    private fun bounds(tag: String) = compose.onNodeWithTag(tag).fetchSemanticsNode().let { node ->
        Rect(node.positionInRoot, Size(node.size.width.toFloat(), node.size.height.toFloat()))
    }

    /** Every text inside [container] has all its lines and lies inside the width of the screen. */
    private fun assertWhole(container: SemanticsMatcher) {
        val screen = bounds("screen")
        val texts = compose.onAllNodes(
            SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult) and
                SemanticsMatcher.keyIsDefined(SemanticsProperties.Text) and hasAnyAncestor(container),
            useUnmergedTree = true,
        )
        val count = texts.fetchSemanticsNodes().size
        assertTrue(count > 0)
        for (index in 0 until count) {
            val layouts = mutableListOf<TextLayoutResult>()
            texts[index].performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            val layout = layouts.single()
            val text = layout.layoutInput.text.text
            val last = layout.lineCount - 1
            assertEquals(text, text.length, layout.getLineEnd(last))
            assertTrue(text, (0..last).none { layout.isLineEllipsized(it) })
            assertTrue(text, layout.getLineBottom(last) <= layout.size.height + 1)
            val node = texts[index].fetchSemanticsNode()
            assertTrue(text, node.positionInRoot.x >= screen.left && node.positionInRoot.x + node.size.width <= screen.right + 1)
            assertTrue(text, node.size.height >= layout.size.height - 1)
        }
    }

    @Test fun buttonsStackAndReturnSideBySideWithTheStandardText() {
        open("1_1")
        compose.await("study-class")
        fun stacked(first: String) {
            compose.runOnIdle { scale.value = 2f }
            compose.waitForIdle()
            val upper = bounds(first)
            val links = bounds("study-links")
            assertTrue(upper.bottom <= links.top)
            assertEquals(upper.left, links.left, 1f)
            assertEquals(upper.width, links.width, 1f)
            for (tag in listOf(first, "study-links")) {
                compose.onNodeWithTag(tag).performScrollTo().assertIsDisplayed()
                assertWhole(hasTestTag(tag))
            }
            compose.runOnIdle { scale.value = 1f }
            compose.waitForIdle()
            assertEquals(bounds(first).top, bounds("study-links").top, 1f)
            assertEquals(bounds(first).height, bounds("study-links").height, 1f)
            assertWhole(hasTestTag(first))
        }
        compose.onNodeWithTag("study-class").assert(hasText(tr("追加クラスで学科を選んでください")))
        stacked("study-class")
        onMain { test.data.preferences.timetableSelectedClasses.value = SampleData.mainClass }
        compose.await("study-syllabus")
        stacked("study-syllabus")
    }

    @Test fun syllabusPagesShowEveryLineWithLargeText() {
        open(SampleData.mainClass)
        compose.tap("study-syllabus")
        compose.await("syllabus-page")
        val row = "syllabus-subject-${SampleSyllabus.full}"
        compose.await("syllabus-grade-2")
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasTestTag(row))
        assertWhole(hasTestTag(row))
        compose.tap(row)
        compose.await("syllabus-detail")
        assertWhole(hasTestTag("syllabus-detail"))
        val page = hasScrollAction()
        for ((tag, title) in listOf("plan" to "授業計画", "evaluation" to "評価", "method" to "進め方・注意点")) {
            compose.tap("syllabus-$tag")
            compose.await(hasText(tr(title)) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
            compose.onNodeWithTag("syllabus-detail").assertDoesNotExist()
            assertWhole(page)
            compose.tap(hasContentDescription(tr("戻る")))
            compose.await("syllabus-detail")
        }
    }
}
