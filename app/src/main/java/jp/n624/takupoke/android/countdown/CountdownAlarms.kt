package jp.n624.takupoke.android.countdown

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import java.io.File
import java.time.Instant
import jp.n624.takupoke.android.TakupokeApplication
import jp.n624.takupoke.android.notifications.NotificationCenter
import jp.n624.takupoke.android.shell.SchoolDatabase
import jp.n624.takupoke.core.common.DocumentStore
import jp.n624.takupoke.core.countdown.CountdownAlarm
import jp.n624.takupoke.core.countdown.CountdownReminders
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

fun countdownReminders(context: Context, documents: DocumentStore, center: NotificationCenter) =
    CountdownReminders(
        documents, center, SystemCountdownAlarm(context.applicationContext), center::shownIdentifiers,
        File(context.noBackupFilesDir, "countdown-delivery"),
    )

/** An inexact alarm: it needs no exact-alarm permission, but the system may delay it. */
private class SystemCountdownAlarm(private val context: Context) : CountdownAlarm {
    override fun set(at: Instant?) {
        val manager = context.getSystemService(AlarmManager::class.java)
        val pending = PendingIntent.getBroadcast(
            context, 0, Intent(context, CountdownAlarmReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        if (at == null) manager.cancel(pending)
        else manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at.toEpochMilli(), pending)
    }
}

/** Runs at the alarm, and after a restart, an app update or a changed clock, when the alarm must be set again. */
class CountdownAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        val application = context.applicationContext as TakupokeApplication
        CoroutineScope(Dispatchers.Main.immediate).launch {
            try {
                val data = application.startup.awaitData()
                withContext(Dispatchers.IO) {
                    if (data != null) data.reminders.deliverDue() else deliverWithoutSettings(application)
                }
            } catch (error: Exception) {
                Log.w("Countdown", "Could not deliver the reminders", error)
            } finally {
                pending.finish()
            }
        }
    }

    /** Reminders need no settings, so unreadable settings must not silence them. */
    private fun deliverWithoutSettings(context: Context) {
        val database = SchoolDatabase(context)
        try {
            countdownReminders(context, database.personal, NotificationCenter(context)).deliverDue()
        } finally {
            database.close()
        }
    }
}
