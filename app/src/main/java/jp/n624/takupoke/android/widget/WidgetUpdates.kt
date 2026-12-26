package jp.n624.takupoke.android.widget

import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.glance.appwidget.updateAll
import jp.n624.takupoke.core.widget.WidgetKind
import jp.n624.takupoke.core.widget.WidgetSnapshot
import jp.n624.takupoke.core.widget.nextWidgetChange
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.Job

/**
 * Draws the widgets again when a lesson or an event starts or ends and at midnight. One alarm that never wakes the
 * device waits for the next such time, and none is set while no widget is placed.
 */
internal object WidgetUpdates {
    /** The shortest window Android 12 allows an inexact alarm. */
    private val window = Duration.ofMinutes(10)

    suspend fun redraw(context: Context) {
        for (kind in placedKinds(context)) widget(kind).updateAll(context)
    }

    fun schedule(context: Context, snapshot: WidgetSnapshot?) {
        val alarms = context.getSystemService(AlarmManager::class.java)
        val pending = PendingIntent.getBroadcast(
            context, 0, Intent(context, WidgetClockReceiver::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val next = nextWidgetChange(snapshot, Instant.now(), placedKinds(context))?.toEpochMilli()
        if (next == null) {
            alarms.cancel(pending)
        } else if (Build.VERSION.SDK_INT < 31 || alarms.canScheduleExactAlarms()) {
            alarms.setExact(AlarmManager.RTC, next, pending)
        } else {
            alarms.setWindow(AlarmManager.RTC, next, window.toMillis(), pending)
        }
    }

    private fun placedKinds(context: Context): Set<WidgetKind> {
        val manager = AppWidgetManager.getInstance(context) ?: return emptySet()
        return WidgetKind.entries.filter { manager.getAppWidgetIds(ComponentName(context, receiver(it))).isNotEmpty() }.toSet()
    }
}

/** Runs at the next change of the widgets, and when the clock, time zone or language was changed. */
class WidgetClockReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val result = goAsync()
        deliver(context.applicationContext, result::finish)
    }

    internal fun deliver(context: Context, finish: () -> Unit, refresh: (Context) -> Job = WidgetSnapshotStore::refresh) {
        refresh(context).invokeOnCompletion { finish() }
    }
}
