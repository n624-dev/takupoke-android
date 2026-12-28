package jp.n624.takupoke.android.timetable

import java.time.LocalDate
import jp.n624.takupoke.core.changes.ChangeAnalysis
import jp.n624.takupoke.core.common.Preference
import jp.n624.takupoke.core.common.PreferenceStore
import jp.n624.takupoke.core.mapping.SavedMapping
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.materials.MaterialLibraryState
import jp.n624.takupoke.core.pdf.PDFAnalysis
import jp.n624.takupoke.core.special.SpecialScheduleAvailability
import jp.n624.takupoke.core.times.SavedTimetableTimes
import jp.n624.takupoke.core.timetable.ArtElective
import jp.n624.takupoke.core.timetable.LessonVisibility
import jp.n624.takupoke.core.timetable.TimetableDaySchedule
import jp.n624.takupoke.core.timetable.TimetableSchedule

/** How far one saved source has been read. */
data class SourceLoad(val ready: Boolean = false, val busy: Boolean = false, val failed: Boolean = false, val message: String? = null) {
    val finished: Boolean get() = ready || failed
}

data class EventsSourceWarning(val year: Int, val message: String, val updateWaiting: Boolean)

/** The saved school events and what is known about their updates. */
data class EventsSource(
    val load: SourceLoad = SourceLoad(),
    val analysis: PDFAnalysis? = null,
    val savedYears: Set<Int> = emptySet(),
    val failedCacheYears: Set<Int> = emptySet(),
    val checkingYears: Set<Int> = emptySet(),
    val cacheWarning: String? = null,
    val sourceWarnings: List<EventsSourceWarning> = emptyList(),
)

/** What the timetable and Home read from the app's models at one moment. */
data class TimetableSources(
    val materials: MaterialLibraryState = MaterialLibraryState(),
    val materialsLoad: SourceLoad = SourceLoad(),
    val specials: SpecialScheduleAvailability = SpecialScheduleAvailability(
        ready = false, busy = false, failed = false, sources = emptyMap(), records = emptyMap(),
    ),
    val events: EventsSource = EventsSource(),
    val mapping: SavedMapping? = null,
    val mappingFailed: Boolean = false,
    val times: SavedTimetableTimes? = null,
    /** The saved data belongs to the current half of the school year. */
    val readyForCurrentPeriod: Boolean = true,
    /** Shared by the screens; built from the data here when it is null. */
    val sourceIndex: TimetableSchedule.SourceIndex? = null,
) {
    val timetable: PDFAnalysis? get() = materials.pdfAnalyses[MaterialKind.timetable.rawValue]
    val changes: ChangeAnalysis? get() = materials.changeAnalysis
    val specialAnalyses = specials.records.values.map { it.analysis }.sortedBy { it.kind.name }

    /**
     * The parts that a week or a detail shows. Loading and checking are not among them: a check that finds the same file,
     * or a download of the same names and times, must not close an open detail.
     */
    internal val scheduleRevision: List<Any?>
        get() = listOf(
            timetable, changes, events.analysis, specialAnalyses, times?.revision, mapping?.revision,
            materials.record(MaterialKind.changes)?.copy(lastAcquiredAt = null, lastCheckedAt = null),
        )

    fun schedule(includesChanges: Boolean, visibility: LessonVisibility = LessonVisibility()) =
        TimetableDaySchedule(timetable, changes, events.analysis, specialAnalyses, includesChanges, times?.data, sourceIndex, visibility)

    fun content(
        classes: List<String>, international: Boolean, includesChanges: Boolean, today: LocalDate, art: ArtElective? = null,
    ) = TimetableContent(
        schedule = schedule(includesChanges, LessonVisibility(art, classes, mapping?.rules)),
        rules = mapping?.rules,
        classes = classes,
        international = international,
        today = today,
        sourceRecord = materials.record(MaterialKind.changes),
    )
}

/** The saved choices of the timetable tab, under the iOS keys. */
class TimetableSettings(store: PreferenceStore) {
    val selectedClasses: Preference<String> = store.string("timetableSelectedClasses")
    val changeClasses: Preference<String> = store.string("timetableChangeClasses")
    val art = store.string(ArtElective.STORAGE_KEY)
    val international: Preference<Boolean> = store.boolean("timetableInternationalStudent")
    val includesChanges: Preference<Boolean> = store.boolean("timetableIncludesChanges", true)
    val changeRange: Preference<String> = store.string("timetableChangeRange", "今日以降")
    val changeSchoolYear: Preference<String> = store.string("changeDefaultSchoolYear")
}
