package jp.n624.takupoke.android.timetable

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import java.time.LocalDate
import java.util.UUID
import jp.n624.takupoke.android.personal.PersonalEventDayView
import jp.n624.takupoke.android.shell.ApplicationData
import jp.n624.takupoke.android.shell.LocalApplicationData
import jp.n624.takupoke.android.shell.LocalNavigator
import jp.n624.takupoke.android.shell.Navigator
import jp.n624.takupoke.core.common.Preference
import jp.n624.takupoke.core.common.SchoolDate
import jp.n624.takupoke.core.events.SchoolEventsModel
import jp.n624.takupoke.core.events.SchoolEventsState
import jp.n624.takupoke.core.materials.FileOperationState
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.materials.MaterialLibraryState
import jp.n624.takupoke.core.notifications.ScheduleUpdateNotice
import jp.n624.takupoke.core.personal.PersonalEventsModel
import jp.n624.takupoke.core.special.SpecialScheduleAvailability
import jp.n624.takupoke.core.timetable.TimetableSchedule

private fun eventsSource(model: SchoolEventsModel, state: SchoolEventsState) = EventsSource(
    load = SourceLoad(state.ready, state.busy, state.failed, state.message),
    analysis = state.analysis,
    savedYears = state.saved.keys,
    failedCacheYears = state.failedCacheYears,
    checkingYears = state.saved.keys.filterTo(mutableSetOf(), model::isChecking),
    cacheWarning = model.cacheWarning,
    sourceWarnings = state.saved.keys.sorted().mapNotNull { year ->
        val presentation = model.sourcePresentation(year)
        presentation?.warningMessage?.let { EventsSourceWarning(year, it, presentation.updateWaiting) }
    },
)

/** The snapshot of all saved data for the timetable and Home. The files' states come from the caller's models. */
@Composable
fun rememberTimetableSources(
    materials: MaterialLibraryState,
    operation: FileOperationState,
    specials: SpecialScheduleAvailability,
    readyForCurrentPeriod: Boolean = true,
    data: ApplicationData = LocalApplicationData.current,
): TimetableSources {
    val events by data.schoolEvents.state.collectAsState()
    val mapping by data.mappings.state.collectAsState()
    val times by data.times.state.collectAsState()
    LaunchedEffect(data) {
        data.mappings.loadIfNeeded()
        data.times.loadIfNeeded()
        data.schoolEvents.loadIfNeeded()
    }
    val timetable = materials.pdfAnalyses[MaterialKind.timetable.rawValue]
    val index = remember(timetable, materials.changeAnalysis, events.analysis, specials.records) {
        TimetableSchedule.SourceIndex(
            TimetableSchedule.SourceIndex.Materials(timetable, materials.changeAnalysis),
            events.analysis,
            specials.records.values.map { it.analysis }.sortedBy { it.kind.name },
        )
    }
    return remember(materials, operation, specials, readyForCurrentPeriod, events, mapping, times, index) {
        TimetableSources(
            materials = materials,
            materialsLoad = SourceLoad(operation.savedFilesAvailable, operation.busy, operation.failed, operation.message),
            specials = specials,
            events = eventsSource(data.schoolEvents, events),
            mapping = mapping.current,
            mappingFailed = mapping.failed,
            times = times.current,
            readyForCurrentPeriod = readyForCurrentPeriod,
            sourceIndex = index,
        )
    }
}

private class AppDestinations(
    private val navigator: Navigator,
    private val settings: TimetableSettings,
    private val personal: PersonalEventsModel,
    private val retry: () -> Unit,
    private val openAction: (TimetableWeekNotice.Action) -> Unit,
) : TimetableDestinations {
    override fun retryMaterials() = retry()

    override fun open(action: TimetableWeekNotice.Action) = openAction(action)

    override fun chooseClasses() = navigator.push("timetable/classes") {
        val value by settings.selectedClasses.flow.collectAsState()
        TimetablePrimaryClassSelection(TimetableSchedule.selectableClasses.toList(), value, settings.selectedClasses::set)
    }

    override fun chooseChangeClasses() = navigator.push("timetable/change-classes") {
        val own by settings.changeClasses.flow.collectAsState()
        val shown by settings.selectedClasses.flow.collectAsState()
        TimetableChangeClassSelection(TimetableSchedule.selectableClasses.toList(), own.ifEmpty { shown }, settings.changeClasses::set)
    }

    override fun showPersonalEvents(shown: Boolean) {
        personal.showsInTimetable = shown
    }

    @Composable
    override fun PersonalEvents(day: LocalDate, close: () -> Unit) = PersonalEventDayView(day, personal, close)
}

private fun Preference<String>.set(next: String) {
    value = next
}

/**
 * The timetable tab of the app. [open] shows the screen of a source document, or reads the named source again;
 * [retryMaterials] reads the saved materials again.
 */
@Composable
fun TimetableView(
    sources: TimetableSources,
    personalEvents: PersonalEventsModel,
    retryMaterials: () -> Unit,
    open: (TimetableWeekNotice.Action) -> Unit,
    todayRequest: Boolean = false,
    onTodayRequestConsumed: () -> Unit = {},
    updateRequest: ScheduleUpdateNotice? = null,
    onUpdateRequestConsumed: () -> Unit = {},
) {
    val preferences = LocalApplicationData.current.preferences
    val navigator = LocalNavigator.current
    val settings = remember(preferences) { TimetableSettings(preferences) }
    val personal by personalEvents.state.collectAsState()
    val today = { SchoolDate.today() }
    val state = TimetableScreenState.remembered(today)

    val screen = remember { UUID.randomUUID() }
    LaunchedEffect(personalEvents, state.week) { personalEvents.show(state.week, screen) }
    DisposableEffect(personalEvents) { onDispose { personalEvents.hide(screen) } }

    TimetableScreen(
        sources, settings, personal,
        AppDestinations(navigator, settings, personalEvents, retryMaterials, open),
        today, state, todayRequest, onTodayRequestConsumed, updateRequest, onUpdateRequestConsumed,
    )
}
