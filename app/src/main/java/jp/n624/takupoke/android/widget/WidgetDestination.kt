package jp.n624.takupoke.android.widget

import android.content.Context
import android.content.Intent
import jp.n624.takupoke.android.MainActivity
import jp.n624.takupoke.core.widget.WidgetKind

/** The place in the app that a tapped widget opens. */
@Suppress("EnumEntryName")
enum class WidgetDestination {
    home, timetable, changes, events, countdown;

    companion object {
        private const val EXTRA = "takupoke.destination"

        fun of(intent: Intent?): WidgetDestination? =
            intent?.getStringExtra(EXTRA)?.let { value -> entries.firstOrNull { it.name == value } }

        fun of(kind: WidgetKind): WidgetDestination = when (kind) {
            WidgetKind.nextLesson, WidgetKind.todayTimetable -> home
            WidgetKind.weekTimetable -> timetable
            WidgetKind.timetableChanges -> changes
            WidgetKind.schoolEvents -> events
            WidgetKind.countdown -> countdown
        }

        /** The action keeps the pending intents of the widgets apart. */
        fun intent(context: Context, kind: WidgetKind): Intent = Intent(context, MainActivity::class.java)
            .setAction("takupoke.widget.${kind.name}")
            .putExtra(EXTRA, of(kind).name)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }
}
