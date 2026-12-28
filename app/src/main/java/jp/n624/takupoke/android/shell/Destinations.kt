package jp.n624.takupoke.android.shell

import androidx.compose.foundation.clickable
import androidx.compose.ui.Modifier
import jp.n624.takupoke.android.changes.ChangeAnalysisView
import jp.n624.takupoke.android.changes.PDFAnalysisView
import jp.n624.takupoke.android.changes.SpecialScheduleAnalysisView
import jp.n624.takupoke.android.countdown.CountdownManagementView
import jp.n624.takupoke.android.events.SchoolEventsSettingsView
import jp.n624.takupoke.android.materials.MaterialsView
import jp.n624.takupoke.android.notifications.NotificationSettingsView
import jp.n624.takupoke.android.personal.PersonalEventsSettingsView
import jp.n624.takupoke.android.settings.SettingsDestinations
import jp.n624.takupoke.android.status.AppStatusSummaryRow
import jp.n624.takupoke.android.status.AppStatusView
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.notifications.ScheduleNotifications
import jp.n624.takupoke.core.special.SpecialScheduleKind

/** The analysis of one selected file. */
fun Navigator.openMaterial(kind: MaterialKind) = push("materials/${kind.rawValue}") {
    val data = LocalApplicationData.current
    if (kind == MaterialKind.changes) ChangeAnalysisView(data.materials, data.mappings)
    else PDFAnalysisView(data.materials, data.mappings, kind)
}

fun Navigator.openSpecial(kind: SpecialScheduleKind) = push("materials/${kind.id}") {
    SpecialScheduleAnalysisView(LocalApplicationData.current.specialSchedules, kind)
}

internal fun settingsDestinations(
    data: ApplicationData,
    notifications: ScheduleNotifications = data.notifications,
) = SettingsDestinations(
    statusSummary = { open -> AppStatusSummaryRow(Modifier.clickable(onClick = open)) },
    status = { AppStatusView() },
    materials = { setupMode -> MaterialsView(setupMode) },
    schoolEvents = { setupMode -> SchoolEventsSettingsView(data.schoolEvents, setupMode) },
    countdown = { CountdownManagementView() },
    personalEvents = { PersonalEventsSettingsView(data.personalEvents) },
    notifications = { NotificationSettingsView(notifications, data.notificationCenter) },
    enableNotificationsFromSetup = notifications::enableFromSetup,
)
