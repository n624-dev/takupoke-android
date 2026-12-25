package jp.n624.takupoke.android.countdown

import java.time.Duration
import java.time.Instant
import jp.n624.takupoke.android.shell.ApplicationData
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.common.addingDays
import jp.n624.takupoke.core.common.dateInJapan
import jp.n624.takupoke.core.common.schoolDate
import jp.n624.takupoke.core.countdown.CountdownClassSelection
import jp.n624.takupoke.core.countdown.CountdownInputs
import jp.n624.takupoke.core.events.countdownAnnouncementCoverage
import jp.n624.takupoke.core.events.countdownSourceEvidence
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch

/**
 * What the countdown reads from the other areas, on the main thread. The exam documents are not connected yet:
 * without `exams` the automatic card of the selected classes stays at "checking the documents".
 */
fun ApplicationData.countdownInputs(at: Instant): CountdownInputs {
    val events = schoolEvents.saved
    val year = SchoolDataPeriod.current(at).schoolYear
    val years = events.keys + (year - 1..year + 1)
    return CountdownInputs(
        events = events.mapValues { it.value.payload },
        sourceEvidence = events.keys.associateWith { schoolEvents.countdownSourceEvidence(it, at) },
        announcementCoverage = years.associateWith { schoolEvents.countdownAnnouncementCoverage(it) },
        loadedPeriod = SchoolDataPeriod.current(at),
        selection = CountdownClassSelection(
            preferences.timetableSelectedClasses.value.split('|').filter { it.isNotEmpty() },
            preferences.timetableInternationalStudent.value,
        ),
    )
}

/** Keeps the cards and reminders current for as long as the process lives. Call once at the start of the app. */
fun ApplicationData.observeCountdown(): Job = scope.launch {
    launch {
        merge(
            schoolEvents.state, preferences.timetableSelectedClasses.flow, preferences.timetableInternationalStudent.flow,
            mappings.state,
        ).conflate().collect { countdown.update() }
    }
    while (true) {
        val now = Instant.now()
        val midnight = now.schoolDate.addingDays(1).dateInJapan() ?: break
        delay(Duration.between(now, midnight).toMillis() + 1)
        countdown.update()
    }
}
