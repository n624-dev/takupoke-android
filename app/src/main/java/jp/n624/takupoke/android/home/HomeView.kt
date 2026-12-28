package jp.n624.takupoke.android.home

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.LocalDate
import java.util.UUID
import jp.n624.takupoke.android.account.AccountDataSettingsView
import jp.n624.takupoke.android.events.SchoolEventsWarnings
import jp.n624.takupoke.android.links.HomeLinkSections
import jp.n624.takupoke.android.links.LinksPreferencesWarning
import jp.n624.takupoke.android.shell.FormContent
import jp.n624.takupoke.android.shell.LocalApplicationData
import jp.n624.takupoke.android.shell.LocalNavigator
import jp.n624.takupoke.android.shell.NavigationRow
import jp.n624.takupoke.android.shell.ScreenScaffold
import jp.n624.takupoke.android.shell.Section
import jp.n624.takupoke.android.timetable.TimetableDetail
import jp.n624.takupoke.android.timetable.TimetableDetailSheet
import jp.n624.takupoke.android.timetable.TimetablePrimaryClassSelection
import jp.n624.takupoke.android.timetable.TimetableSources
import jp.n624.takupoke.android.timetable.decodeClasses
import jp.n624.takupoke.core.changes.ChangeNormalizer
import jp.n624.takupoke.core.common.schoolDate
import jp.n624.takupoke.core.events.SchoolEventsCoverage
import jp.n624.takupoke.core.home.HomeSchedule
import jp.n624.takupoke.core.home.HomeScheduleClock
import jp.n624.takupoke.core.home.homeDetailRevision
import jp.n624.takupoke.core.home.homeUpdateNotice
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.personal.PersonalEventDay
import jp.n624.takupoke.core.personal.PersonalEventsModel
import jp.n624.takupoke.core.special.ScheduleLoadState
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.special.scheduleWarning
import jp.n624.takupoke.core.timetable.ArtElective
import jp.n624.takupoke.core.timetable.TimetableSchedule

/** What Home asks of the documents' models; [sources] of [HomeView] shows the result. */
class HomeDocumentActions(
    val loadMaterials: () -> Unit,
    val loadSpecials: () -> Unit,
    val openSpecial: (SpecialScheduleKind) -> Unit,
)

@Composable
fun HomeView(
    sources: TimetableSources,
    documents: HomeDocumentActions,
    personalEvents: PersonalEventsModel?,
    openTimetable: () -> Unit,
    countdowns: @Composable () -> Unit,
) {
    val links = LocalApplicationData.current.links
    ScreenScaffold(tr("たくポケ")) { padding ->
        FormContent(Modifier.padding(padding).testTag("home")) {
            UpdateNotice()
            LinksPreferencesWarning(links)
            Today(sources, documents, personalEvents, openTimetable)
            countdowns()
            HomeLinkSections(links)
        }
    }
}

/** Observes the distributed data alone, so a check that starts or ends does not evaluate the lessons again. */
@Composable
private fun UpdateNotice() {
    val app = LocalApplicationData.current
    val navigator = LocalNavigator.current
    val links by app.links.state.collectAsStateWithLifecycle()
    val mappings by app.mappings.state.collectAsStateWithLifecycle()
    val times by app.times.state.collectAsStateWithLifecycle()
    val syllabus by app.syllabus.state.collectAsStateWithLifecycle()
    val notice = homeUpdateNotice(links, mappings, times, syllabus) ?: return
    Section {
        NavigationRow(notice, Modifier.testTag("home-update-notice")) { navigator.push("account-data") { AccountDataSettingsView() } }
    }
}

@Composable
private fun Today(
    sources: TimetableSources,
    documents: HomeDocumentActions,
    personalEvents: PersonalEventsModel?,
    openTimetable: () -> Unit,
) {
    val app = LocalApplicationData.current
    val navigator = LocalNavigator.current
    val classesValue by app.preferences.timetableSelectedClasses.flow.collectAsStateWithLifecycle()
    val art by app.preferences.timetableArtElective.flow.collectAsStateWithLifecycle()
    val international by app.preferences.timetableInternationalStudent.flow.collectAsStateWithLifecycle()
    val changeSchoolYear by app.preferences.changeDefaultSchoolYear.flow.collectAsStateWithLifecycle()
    // Each boundary draws again; the time itself is always read anew.
    app.homeClock.epoch.collectAsStateWithLifecycle().value
    val now = app.homeClock.currentDate
    val day = now.schoolDate
    val classes = remember(classesValue) { decodeClasses(classesValue) }

    // Home shows the confirmed changes whatever the timetable tab shows.
    val content = remember(sources, classes, international, art, day) {
        sources.content(classes, international, includesChanges = true, today = day, art = ArtElective.fromRawValue(art))
    }
    val home = remember(content) { HomeSchedule(content.presentation, day, classes, international) }
    val revision = remember(home) {
        homeDetailRevision(
            home, international, sources.materials, sources.specials, sources.times?.revision, sources.mapping?.revision,
        )
    }
    var detail by remember(revision) { mutableStateOf<TimetableDetail?>(null) }
    FollowTime(app.homeClock, home, revision, sources.readyForCurrentPeriod)

    val year = ChangeNormalizer.effectiveSchoolYear(changeSchoolYear, day)
    val state = HomeTodayState(
        home = home,
        now = now,
        materials = sources.materialsLoad.let { ScheduleLoadState(it.ready, it.busy, it.failed) },
        specials = sources.specials,
        eventsReady = sources.events.load.ready,
        eventsAvailable = SchoolEventsCoverage(sources.events.savedYears).contains(day),
        materialWarnings = listOf(MaterialKind.timetable, MaterialKind.changes).mapNotNull { sources.materials.scheduleWarning(it, year) },
        namesUnavailable = sources.mappingFailed && sources.mapping == null,
        personalEvents = personalEvents?.let { personalItems(it, day) }.orEmpty(),
    )
    val actions = HomeTodayActions(
        openTimetable = openTimetable,
        retryLoading = {
            documents.loadMaterials()
            documents.loadSpecials()
            app.schoolEvents.loadIfNeeded()
            app.mappings.loadIfNeeded()
        },
        retrySpecials = documents.loadSpecials,
        openSpecial = documents.openSpecial,
        selectClass = {
            navigator.push("home/class") {
                val setting = LocalApplicationData.current.preferences.timetableSelectedClasses
                val value by setting.flow.collectAsStateWithLifecycle()
                TimetablePrimaryClassSelection(TimetableSchedule.selectableClasses, value, { setting.value = it })
            }
        },
        select = {
            detail = when (it) {
                is HomeSchedule.Selection.Lesson -> TimetableDetail.Lesson(it.selection)
                is HomeSchedule.Selection.Special -> TimetableDetail.Special(it.selection)
                is HomeSchedule.Selection.Change -> TimetableDetail.Change(it.selection)
            }
        },
    )
    HomeTodayView(state, actions) { SchoolEventsWarnings(app.schoolEvents) }
    detail?.let { TimetableDetailSheet(it, content) { detail = null } }
}

/** Gives the clock today's lessons while Home is shown, and tells it when the device's time was changed. */
@Composable
private fun FollowTime(clock: HomeScheduleClock, home: HomeSchedule, revision: List<Any?>, ready: Boolean) {
    LifecycleResumeEffect(clock, revision, ready) {
        clock.configure(home.activityIntervals)
        onPauseOrDispose {}
    }
    val context = LocalContext.current
    DisposableEffect(clock, context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = clock.refresh()
        }
        val changes = IntentFilter(Intent.ACTION_TIME_CHANGED).apply { addAction(Intent.ACTION_TIMEZONE_CHANGED) }
        ContextCompat.registerReceiver(context, receiver, changes, ContextCompat.RECEIVER_NOT_EXPORTED)
        onDispose {
            context.unregisterReceiver(receiver)
            clock.configure(emptyList())
        }
    }
}

@Composable
private fun personalItems(model: PersonalEventsModel, day: LocalDate): List<PersonalEventDay.Item> {
    val screen = remember { UUID.randomUUID() }
    LaunchedEffect(model, day) { model.show(day, screen) }
    DisposableEffect(model) { onDispose { model.hide(screen) } }
    val state by model.state.collectAsStateWithLifecycle()
    return if (state.showsOnHome) state.items(day) else emptyList()
}
