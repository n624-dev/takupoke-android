package jp.n624.takupoke.android.shell

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import jp.n624.takupoke.android.countdown.CountdownNotificationDestination
import jp.n624.takupoke.android.events.SchoolEventsSettingsView
import jp.n624.takupoke.android.widget.WidgetDestination
import jp.n624.takupoke.core.notifications.ScheduleNotifications
import jp.n624.takupoke.core.notifications.ScheduleUpdateNotice

@Suppress("EnumEntryName")
enum class AppTab { home, links, timetable, settings }

/** The selected tab and the open screens of every tab. It survives a rotation, but not the end of the process. */
class AppNavigation : ViewModel() {
    var selected by mutableStateOf(AppTab.home)
        private set
    // The Settings stack survives rotation. Only a new navigation needs to resume from preferences.
    var setupChecked by mutableStateOf(false)
    var showingSetup by mutableStateOf(false)
    val setup = Navigator()
    var todayRequest by mutableStateOf(false)
    var updateRequest by mutableStateOf<ScheduleUpdateNotice?>(null)
    var pendingWidget by mutableStateOf<WidgetDestination?>(null)
    private val navigators = AppTab.entries.associateWith { Navigator() }
    var schoolDataGeneration by mutableIntStateOf(0)
        private set

    /** A destination can hold a whole lesson even when its tab is not composed. */
    fun useSchoolData(generation: Int) {
        if (schoolDataGeneration == generation) return
        navigators.values.forEach { it.popToRoot() }
        updateRequest = null
        todayRequest = false
        setupChecked = false
        showingSetup = false
        schoolDataGeneration = generation
    }

    fun navigator(tab: AppTab): Navigator = navigators.getValue(tab)

    override fun onCleared() {
        navigators.values.forEach { it.release() }
        setup.popToRoot()
    }

    /** A tab that is already shown returns to its first screen. */
    fun select(tab: AppTab) {
        if (tab == selected) navigator(tab).popToRoot()
        selected = tab
    }

    fun openTimetable() {
        todayRequest = true
        show(AppTab.timetable)
    }

    fun open(update: ScheduleUpdateNotice) {
        todayRequest = false
        updateRequest = update
        show(AppTab.timetable)
    }

    fun open(countdown: ScheduleNotifications.CountdownDestination) {
        show(AppTab.home)
        navigator(AppTab.home).push("countdown/notification") { CountdownNotificationDestination(countdown) }
    }

    fun open(destination: WidgetDestination, data: ApplicationData) = when (destination) {
        WidgetDestination.home, WidgetDestination.countdown -> show(AppTab.home)
        WidgetDestination.timetable, WidgetDestination.changes -> openTimetable()
        WidgetDestination.events -> {
            show(AppTab.settings)
            navigator(AppTab.settings).push("settings/events") { SchoolEventsSettingsView(data.schoolEvents) }
        }
    }

    private fun show(tab: AppTab) {
        navigator(tab).popToRoot()
        selected = tab
    }
}
