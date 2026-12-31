package jp.n624.takupoke.android.widget

import android.content.res.Configuration
import android.view.View
import android.view.View.MeasureSpec
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.FrameLayout
import android.widget.TextView
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.glance.appwidget.ExperimentalGlanceRemoteViewsApi
import androidx.glance.appwidget.GlanceRemoteViews
import jp.n624.takupoke.android.testing.LaunchedApp
import jp.n624.takupoke.android.testing.SampleData
import jp.n624.takupoke.android.testing.TestData
import jp.n624.takupoke.android.testing.fill
import jp.n624.takupoke.android.testing.onMain
import jp.n624.takupoke.android.testing.targetContext
import jp.n624.takupoke.core.widget.WidgetCard
import jp.n624.takupoke.core.widget.WidgetColumn
import jp.n624.takupoke.core.widget.WidgetFamily
import jp.n624.takupoke.core.widget.WidgetGrid
import jp.n624.takupoke.core.widget.WidgetKind
import jp.n624.takupoke.core.widget.WidgetNode
import jp.n624.takupoke.core.widget.WidgetPlace
import jp.n624.takupoke.core.widget.WidgetRow
import jp.n624.takupoke.core.widget.WidgetText
import jp.n624.takupoke.core.widget.WidgetViews
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class WidgetRenderTest {
    @get:Rule val compose = createEmptyComposeRule()

    private fun labels(node: WidgetNode?): List<String> = when (node) {
        is WidgetText -> listOf(node.text)
        is WidgetRow -> node.children.flatMap(::labels)
        is WidgetColumn -> node.children.flatMap(::labels)
        is WidgetCard -> labels(node.child)
        is WidgetPlace -> labels(node.child)
        is WidgetGrid -> node.boxes.flatMap { labels(it.content) }
        else -> emptyList()
    }

    private fun visible(view: View): List<String> = when {
        view.visibility != View.VISIBLE || view.width == 0 || view.height == 0 -> emptyList()
        view is TextView -> listOf(view.text.toString())
        view is ViewGroup -> (0 until view.childCount).flatMap { visible(view.getChildAt(it)) }
        else -> emptyList()
    }

    @OptIn(ExperimentalGlanceRemoteViewsApi::class)
    @Test fun remoteViewsKeepEveryLabelAcrossWidgetSizes() {
        TestData(SampleData.network()).use { test ->
            SampleData.fill(test)
            val shown = LaunchedApp(test).use {
                compose.waitUntil(10_000) {
                    val snapshot = WidgetSnapshotStore.shown.value.snapshot
                    snapshot != null && snapshot.countdowns.size == 2 && snapshot.days.any { day -> day.lessons.isNotEmpty() }
                }
                WidgetSnapshotStore.shown.value
            }
            for ((width, height) in listOf(320 to 80, 160 to 160, 320 to 160, 320 to 320, 640 to 320)) {
                val configuration = Configuration(targetContext.resources.configuration).apply {
                    val mode = if (height == 320) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
                    uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or mode
                    fontScale = if (width == 640) 2f else 1f
                }
                val context = targetContext.createConfigurationContext(configuration)
                val w = width.toDouble()
                val h = height.toDouble()
                val inset = WidgetFamily.padding(w, h) * 2
                val views = WidgetViews(PaintTextMeasure(context), WidgetFamily.of(w, h), w - inset, h - inset)
                val size = DpSize(width.dp, height.dp)
                for (kind in WidgetKind.entries) {
                    val expected = labels(views.view(kind, shown.snapshot, shown.at)).filter(String::isNotEmpty)
                    val remote = runBlocking {
                        GlanceRemoteViews().compose(context, size) { WidgetContent(kind, shown.snapshot, shown.at) }.remoteViews
                    }
                    val actual = onMain {
                        val frame = FrameLayout(context)
                        frame.addView(remote.apply(context, frame), MATCH_PARENT, MATCH_PARENT)
                        fun exact(dp: Int) = MeasureSpec.makeMeasureSpec(
                            (dp * context.resources.displayMetrics.density).toInt(), MeasureSpec.EXACTLY,
                        )
                        frame.measure(exact(width), exact(height))
                        frame.layout(0, 0, frame.measuredWidth, frame.measuredHeight)
                        visible(frame).filter(String::isNotEmpty)
                    }
                    assertTrue("$kind $size", expected.isNotEmpty())
                    assertEquals("$kind $size", expected.sorted(), actual.sorted())
                }
            }
        }
    }
}
