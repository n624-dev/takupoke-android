package jp.n624.takupoke.android.widget

import android.appwidget.AppWidgetManager
import android.content.Context
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.glance.GlanceId
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.provideContent
import jp.n624.takupoke.core.widget.WidgetKind

abstract class TakupokeWidget(private val kind: WidgetKind) : GlanceAppWidget() {
    override val sizeMode = SizeMode.Exact

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        WidgetSnapshotStore.load(context)
        provideContent {
            val shown by WidgetSnapshotStore.shown.collectAsState()
            WidgetContent(kind, shown.snapshot, shown.at)
        }
    }
}

// Glance finds the placed widgets by class, so each kind has its own.
class NextLessonWidget : TakupokeWidget(WidgetKind.nextLesson)
class TodayTimetableWidget : TakupokeWidget(WidgetKind.todayTimetable)
class WeekTimetableWidget : TakupokeWidget(WidgetKind.weekTimetable)
class TimetableChangesWidget : TakupokeWidget(WidgetKind.timetableChanges)
class SchoolEventsWidget : TakupokeWidget(WidgetKind.schoolEvents)
class CountdownWidget : TakupokeWidget(WidgetKind.countdown)

abstract class TakupokeWidgetReceiver(kind: WidgetKind) : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = widget(kind)

    /** Also runs after a restart of the device and an update of the app, which drop the alarm. */
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        super.onUpdate(context, appWidgetManager, appWidgetIds)
        WidgetSnapshotStore.refresh(context.applicationContext)
    }

    override fun onDisabled(context: Context) {
        super.onDisabled(context)
        WidgetSnapshotStore.refresh(context.applicationContext)
    }
}

class NextLessonWidgetReceiver : TakupokeWidgetReceiver(WidgetKind.nextLesson)
class TodayTimetableWidgetReceiver : TakupokeWidgetReceiver(WidgetKind.todayTimetable)
class WeekTimetableWidgetReceiver : TakupokeWidgetReceiver(WidgetKind.weekTimetable)
class TimetableChangesWidgetReceiver : TakupokeWidgetReceiver(WidgetKind.timetableChanges)
class SchoolEventsWidgetReceiver : TakupokeWidgetReceiver(WidgetKind.schoolEvents)
class CountdownWidgetReceiver : TakupokeWidgetReceiver(WidgetKind.countdown)

internal fun widget(kind: WidgetKind): GlanceAppWidget = when (kind) {
    WidgetKind.nextLesson -> NextLessonWidget()
    WidgetKind.todayTimetable -> TodayTimetableWidget()
    WidgetKind.weekTimetable -> WeekTimetableWidget()
    WidgetKind.timetableChanges -> TimetableChangesWidget()
    WidgetKind.schoolEvents -> SchoolEventsWidget()
    WidgetKind.countdown -> CountdownWidget()
}

internal fun receiver(kind: WidgetKind): Class<out GlanceAppWidgetReceiver> = when (kind) {
    WidgetKind.nextLesson -> NextLessonWidgetReceiver::class.java
    WidgetKind.todayTimetable -> TodayTimetableWidgetReceiver::class.java
    WidgetKind.weekTimetable -> WeekTimetableWidgetReceiver::class.java
    WidgetKind.timetableChanges -> TimetableChangesWidgetReceiver::class.java
    WidgetKind.schoolEvents -> SchoolEventsWidgetReceiver::class.java
    WidgetKind.countdown -> CountdownWidgetReceiver::class.java
}
