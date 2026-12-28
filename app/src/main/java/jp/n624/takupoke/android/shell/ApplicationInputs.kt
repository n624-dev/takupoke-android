package jp.n624.takupoke.android.shell

import java.time.Instant
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.countdown.CountdownClassSelection
import jp.n624.takupoke.core.countdown.CountdownExamSources
import jp.n624.takupoke.core.countdown.CountdownInputs
import jp.n624.takupoke.core.countdown.CountdownState
import jp.n624.takupoke.core.countdown.countdownAvailability
import jp.n624.takupoke.core.events.countdownAnnouncementCoverage
import jp.n624.takupoke.core.events.countdownSourceEvidence
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.timetable.ArtElective
import jp.n624.takupoke.core.timetable.TimetableSchedule
import jp.n624.takupoke.core.widget.WidgetSnapshotBuilder
import jp.n624.takupoke.core.widget.WidgetSnapshotSources

private fun classes(value: String) = value.split('|').filter { it.isNotEmpty() }

/** What the countdown reads from the other areas. Only the public events are used while the school data cannot be opened. */
internal fun ApplicationData.countdownInputs(at: Instant): CountdownInputs? {
    val application = state.value
    if (!application.readyForCurrentPeriod && !application.retentionFailure) return null
    val saved = schoolEvents.saved
    val year = SchoolDataPeriod.current(at).schoolYear
    return CountdownInputs(
        events = saved.mapValues { it.value.payload },
        sourceEvidence = saved.keys.associateWith { schoolEvents.countdownSourceEvidence(it, at) },
        announcementCoverage = (saved.keys + (year - 1..year + 1)).associateWith { schoolEvents.countdownAnnouncementCoverage(it) },
        loadedPeriod = application.loadedPeriod,
        selection = CountdownClassSelection(
            classes(preferences.timetableSelectedClasses.value).filter { it in TimetableSchedule.selectableClasses },
            preferences.timetableInternationalStudent.value,
            ArtElective.fromRawValue(preferences.timetableArtElective.value),
        ),
        exams = if (application.ready) examSources() else null,
    )
}

private fun ApplicationData.examSources(): CountdownExamSources {
    val regular = materials.state.value
    val special = specialSchedules.state.value
    return CountdownExamSources(
        materials = regular.library, materialsReady = regular.operation.countdownReady, materialsFailed = regular.operation.documentFailed,
        changeSchoolYear = materials.automaticChangeSchoolYear,
        specials = special.countdownAvailability, specialAnalyses = special.scheduleAnalyses,
        rejectedExamRecovery = SpecialScheduleKind.exam in special.rejectedRecoveryKinds,
        events = schoolEvents.analysis, times = times.current?.data,
        mapping = mappings.current?.rules, mappingRevision = mappings.current?.revision,
        sourceIndex = scheduleSourceIndex(),
    )
}

/** The same sources and readiness as Home. Loading sources never replace the last complete snapshot. */
internal fun ApplicationData.widgetSources(): WidgetSnapshotSources {
    val regular = materials.state.value
    val special = specialSchedules.state.value
    val names = mappings.state.value
    val lessonTimes = times.state.value
    val cards = countdown.state.value
    return WidgetSnapshotSources(
        scheduleReady = regular.operation.widgetReady && special.operation.widgetReady,
        countdownsLoaded = cards.storageState != CountdownState.StorageState.unloaded,
        namesSettled = names.ready || names.failed,
        timesSettled = lessonTimes.ready || lessonTimes.failed,
        timetable = regular.library.pdfAnalyses[MaterialKind.timetable.rawValue],
        changes = regular.library.changeAnalysis,
        schoolEvents = schoolEvents.state.value,
        specials = special.scheduleAnalyses,
        rules = names.current?.rules,
        times = lessonTimes.current?.data,
        countdowns = cards.cards,
        automaticCandidates = cards.automaticCandidates,
        classes = classes(preferences.timetableSelectedClasses.value),
        changeClasses = classes(preferences.timetableChangeClasses.value),
        international = preferences.timetableInternationalStudent.value,
        art = ArtElective.fromRawValue(preferences.timetableArtElective.value),
        personal = personalEvents.widgetEvents(WidgetSnapshotBuilder.weeks(homeClock.currentDate)),
    )
}
