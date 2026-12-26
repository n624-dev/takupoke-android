package jp.n624.takupoke.android.shots

import android.content.Intent
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.glance.appwidget.ExperimentalGlanceRemoteViewsApi
import androidx.glance.appwidget.GlanceRemoteViews
import androidx.test.core.app.ActivityScenario
import jp.n624.takupoke.android.testing.LaunchedApp
import jp.n624.takupoke.android.testing.SampleData
import jp.n624.takupoke.android.testing.TestData
import jp.n624.takupoke.android.testing.fill
import jp.n624.takupoke.android.testing.targetContext
import jp.n624.takupoke.android.testing.waitUntil
import jp.n624.takupoke.android.widget.WidgetContent
import jp.n624.takupoke.android.widget.WidgetSnapshotStore
import jp.n624.takupoke.core.widget.WidgetKind
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test

/** The six home screen widgets as remote views in an empty activity, two or three to a picture. */
class WidgetScenes {
    @get:Rule val compose = createEmptyComposeRule()
    private val screenshots by lazy { Screenshots(compose) }

    @OptIn(ExperimentalGlanceRemoteViewsApi::class)
    @Test fun widgets() {
        screenshots.begin("widgets")
        TestData(SampleData.network()).use { test ->
            SampleData.fill(test)
            val shown = LaunchedApp(test).use {
                waitUntil("the widgets get their data") {
                    val snapshot = WidgetSnapshotStore.shown.value.snapshot
                    snapshot != null && snapshot.countdowns.size == 2 && snapshot.days.any { day -> day.lessons.isNotEmpty() }
                }
                WidgetSnapshotStore.shown.value
            }
            val pages = listOf(
                listOf(WidgetKind.nextLesson, WidgetKind.todayTimetable),
                listOf(WidgetKind.weekTimetable),
                listOf(WidgetKind.timetableChanges, WidgetKind.schoolEvents, WidgetKind.countdown),
            )
            ActivityScenario.launch<ComponentActivity>(Intent(targetContext, ComponentActivity::class.java)).use { scenario ->
                pages.forEachIndexed { page, kinds ->
                    val views = runBlocking {
                        kinds.map { kind ->
                            val height = if (kind == WidgetKind.weekTimetable) 320.dp else 160.dp
                            kind to GlanceRemoteViews().compose(targetContext, DpSize(320.dp, height)) {
                                WidgetContent(kind, shown.snapshot, shown.at)
                            }.remoteViews
                        }
                    }
                    scenario.onActivity { activity ->
                        val density = activity.resources.displayMetrics.density
                        fun pixels(dp: Int) = (dp * density).toInt()
                        val column = LinearLayout(activity).apply {
                            orientation = LinearLayout.VERTICAL
                            setPadding(pixels(8), pixels(48), pixels(8), 0)
                        }
                        for ((kind, remote) in views) {
                            val frame = FrameLayout(activity)
                            frame.addView(remote.apply(activity, frame), MATCH_PARENT, MATCH_PARENT)
                            val height = if (kind == WidgetKind.weekTimetable) 320 else 160
                            val params = LinearLayout.LayoutParams(pixels(320), pixels(height))
                            params.bottomMargin = pixels(8)
                            column.addView(frame, params)
                        }
                        activity.setContentView(column)
                    }
                    screenshots.take("widgets-${page + 1}")
                }
            }
        }
    }
}
