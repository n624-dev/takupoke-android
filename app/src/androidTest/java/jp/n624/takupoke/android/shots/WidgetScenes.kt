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

/** The six home screen widgets as remote views in an empty activity, up to three to a picture. */
class WidgetScenes {
    @get:Rule val compose = createEmptyComposeRule()
    private val screenshots by lazy { Screenshots(compose) }

    private class Place(val kind: WidgetKind, val width: Int, val height: Int)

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
            fun medium(vararg kinds: WidgetKind) = kinds.map { Place(it, 320, 160) }
            val screen = targetContext.resources.configuration
            // The extra-large size needs a tablet; a small phone has no height for two large widgets.
            val large = listOf(WidgetKind.nextLesson, WidgetKind.todayTimetable, WidgetKind.timetableChanges, WidgetKind.schoolEvents)
                .map { Place(it, if (screen.screenWidthDp >= 800) 715 else 320, 340) }
                .chunked(if (screen.screenHeightDp >= 740) 2 else 1)
            val pages = listOf(
                "widgets-1" to medium(WidgetKind.nextLesson, WidgetKind.todayTimetable),
                "widgets-2" to listOf(Place(WidgetKind.weekTimetable, 320, 320)),
                "widgets-3" to medium(WidgetKind.timetableChanges, WidgetKind.schoolEvents, WidgetKind.countdown),
            ) + large.mapIndexed { index, places -> "widgets-large-${index + 1}" to places }
            ActivityScenario.launch<ComponentActivity>(Intent(targetContext, ComponentActivity::class.java)).use { scenario ->
                for ((name, places) in pages) {
                    val views = runBlocking {
                        places.map { place ->
                            place to GlanceRemoteViews().compose(targetContext, DpSize(place.width.dp, place.height.dp)) {
                                WidgetContent(place.kind, shown.snapshot, shown.at)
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
                        for ((place, remote) in views) {
                            val frame = FrameLayout(activity)
                            frame.addView(remote.apply(activity, frame), MATCH_PARENT, MATCH_PARENT)
                            val params = LinearLayout.LayoutParams(pixels(place.width), pixels(place.height))
                            params.bottomMargin = pixels(8)
                            column.addView(frame, params)
                        }
                        activity.setContentView(column)
                    }
                    screenshots.take(name)
                }
            }
        }
    }
}
