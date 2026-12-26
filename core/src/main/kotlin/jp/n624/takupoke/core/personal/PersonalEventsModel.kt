package jp.n624.takupoke.core.personal

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import jp.n624.takupoke.core.common.PreferenceStore
import jp.n624.takupoke.core.common.addingDays
import jp.n624.takupoke.core.common.dateInJapan
import jp.n624.takupoke.core.common.iso8601
import jp.n624.takupoke.core.common.monday
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class PersonalCalendar(
    val id: String,
    val title: String,
    /** The account that holds the calendar. */
    val account: String,
    /** Two accounts can have the same name. */
    val accountID: String,
    val color: PersonalEventColor? = null,
)

enum class PersonalEventsAccess { notDetermined, allowed, denied }

/** The calendars could not be read although the permission is there. Carries no calendar data. */
class PersonalEventsReadException : Exception("The calendars could not be read")

/** Reads the user's calendars. Tests replace it with fictional calendars. */
interface PersonalEventSource {
    suspend fun access(): PersonalEventsAccess
    suspend fun requestAccess(): PersonalEventsAccess

    @Throws(PersonalEventsReadException::class)
    suspend fun calendars(): List<PersonalCalendar>

    @Throws(PersonalEventsReadException::class)
    suspend fun events(calendars: Set<String>, start: Instant, end: Instant): List<PersonalEvent>

    /** Calls [onChange] on any thread when another app changes a calendar; null stops it. Needs the permission. */
    fun observe(onChange: (() -> Unit)?)
}

data class PersonalEventsState(
    val access: PersonalEventsAccess = PersonalEventsAccess.notDetermined,
    val calendars: List<PersonalCalendar> = emptyList(),
    /** The events of each day of the loaded weeks. Screens use [items], which respects the settings. */
    val days: Map<LocalDate, List<PersonalEventDay.Item>> = emptyMap(),
    val requesting: Boolean = false,
    val enabled: Boolean = false,
    val chosen: Set<String> = emptySet(),
    val showsInTimetable: Boolean = true,
    val showsOnHome: Boolean = false,
    val showsInWidgets: Boolean = false,
    /** One choice for the app's timetable and the week widget. */
    val exactStyle: PersonalEventExactStyle = PersonalEventExactStyle.frame,
    val widgetPriority: PersonalEventWidgetPriority = PersonalEventWidgetPriority.upcoming,
) {
    val active: Boolean get() = enabled && access == PersonalEventsAccess.allowed && chosen.isNotEmpty()

    /** A widget checks the system permission itself, even before this model has read the calendars. */
    fun allowsWidgetSelection(selection: String?): Boolean =
        enabled && showsInWidgets && chosen.isNotEmpty() && selection != null && selection == PersonalEventSettings.widgetSelection(chosen)

    fun items(day: LocalDate): List<PersonalEventDay.Item> = if (active) days[day].orEmpty() else emptyList()

    /** What the timetable shows of one week. A prepared week page is built again only when this changes. */
    fun timetableRevision(week: LocalDate): List<String> {
        if (!active) return emptyList()
        val items = (0 until 7).flatMap { offset ->
            val day = week.addingDays(offset)
            days[day].orEmpty().map { day to it }
        }
        if (items.isEmpty()) return emptyList()
        return listOf(showsInTimetable.toString(), exactStyle.name) + items.flatMap { (day, item) ->
            listOf(day.iso8601, item.event.id, item.event.title, item.minutes?.toString() ?: "", item.event.color?.toString() ?: "")
        }
    }
}

/**
 * The calendar link's settings and the events of the weeks on screen, kept in memory. Only the widgets' snapshot
 * holds some of them in a file, while they are shown there.
 *
 * Use it on the thread of [scope] only (the main thread in the app). [scope] must not start coroutines in place.
 */
class PersonalEventsModel(
    /** The settings screen needs it to show the system's permission request. */
    val source: PersonalEventSource,
    private val defaults: PreferenceStore,
    private val scope: CoroutineScope,
    /** Builds the widgets' snapshot again. */
    private val scheduleWidgetSnapshot: () -> Unit = {},
    /** Takes the events out of the saved snapshot at once. */
    private val removeWidgetPersonalEvents: () -> Unit = {},
) {
    private val _state = MutableStateFlow(
        PersonalEventsState(
            enabled = defaults.boolean(PersonalEventSettings.enabledKey).value,
            chosen = PersonalEventSettings.calendars(defaults.string(PersonalEventSettings.calendarsKey).value),
            showsInTimetable = defaults.boolean(PersonalEventSettings.showsInTimetableKey, true).value,
            showsOnHome = defaults.boolean(PersonalEventSettings.showsOnHomeKey).value,
            showsInWidgets = defaults.boolean(PersonalEventSettings.showsInWidgetsKey).value,
            exactStyle = PersonalEventExactStyle.of(defaults.string(PersonalEventSettings.exactStyleKey).value)
                ?: PersonalEventExactStyle.frame,
            widgetPriority = PersonalEventWidgetPriority.of(defaults.string(PersonalEventSettings.widgetPriorityKey).value)
                ?: PersonalEventWidgetPriority.upcoming,
        )
    )
    val state: StateFlow<PersonalEventsState> = _state.asStateFlow()

    /** The weeks each screen shows, with the weeks beside them. */
    private val shown = mutableMapOf<UUID, Set<LocalDate>>()
    private var loadedWeeks: Set<LocalDate> = emptySet()

    /** The weeks in `days`, which stay there while a refresh reads them again. */
    private var heldWeeks: Set<LocalDate> = emptySet()

    /** The weeks of the widgets' snapshot. */
    private var widgetWeeks: Set<LocalDate> = emptySet()

    /** Snapshots that wait for [loading] and then read the result themselves. */
    private var waitingSnapshots = 0

    /** Whether the snapshot has been cleared since it last took events. */
    private var widgetEventsRemoved = false

    /** False until the permission has been read once. */
    private var accessKnown = false

    /** The calendars behind `days`. */
    private var readCalendars: Set<String> = emptySet()
    private var loading: Job? = null
    private var loadingWeeks: Set<LocalDate> = emptySet()

    /** Set until a refresh has read the calendars, also when paging replaces that refresh. */
    private var calendarsOutdated = true

    /** The current attempt to turn the link on; an older request must not finish a newer one. */
    private var attempt: UUID? = null
    private var observing = false
    private var changed: Job? = null

    var showsInTimetable: Boolean
        get() = state.value.showsInTimetable
        set(value) {
            defaults.boolean(PersonalEventSettings.showsInTimetableKey, true).value = value
            _state.update { it.copy(showsInTimetable = value) }
        }

    var showsOnHome: Boolean
        get() = state.value.showsOnHome
        set(value) {
            defaults.boolean(PersonalEventSettings.showsOnHomeKey).value = value
            _state.update { it.copy(showsOnHome = value) }
        }

    var showsInWidgets: Boolean
        get() = state.value.showsInWidgets
        set(value) {
            defaults.boolean(PersonalEventSettings.showsInWidgetsKey).value = value
            _state.update { it.copy(showsInWidgets = value) }
            if (value) updateWidgets() else removeWidgetEvents()
        }

    var exactStyle: PersonalEventExactStyle
        get() = state.value.exactStyle
        set(value) {
            defaults.string(PersonalEventSettings.exactStyleKey).value = value.name
            _state.update { it.copy(exactStyle = value) }
            updateWidgets()
        }

    var widgetPriority: PersonalEventWidgetPriority
        get() = state.value.widgetPriority
        set(value) {
            defaults.string(PersonalEventSettings.widgetPriorityKey).value = value.name
            _state.update { it.copy(widgetPriority = value) }
            updateWidgets()
        }

    /**
     * Asks for the permission when the link is turned on without it; if it is refused the link stays off. Android can
     * ask again after a refusal, and answers by itself once it no longer shows its dialog.
     */
    fun setEnabled(value: Boolean) {
        attempt = null
        _state.update { it.copy(requesting = false) }
        if (!value) {
            save(enabled = false)
            removeWidgetEvents()
            refresh()
            return
        }
        val current = UUID.randomUUID()
        attempt = current
        _state.update { it.copy(requesting = true) }
        scope.launch {
            var result = source.access()
            if (attempt != current) return@launch
            if (result != PersonalEventsAccess.allowed) {
                result = source.requestAccess()
                if (attempt != current) return@launch
            }
            attempt = null
            accessKnown = true
            _state.update { it.copy(requesting = false, access = result) }
            save(enabled = result == PersonalEventsAccess.allowed)
            refresh()
            updateWidgets()
        }
    }

    fun choose(calendar: PersonalCalendar, included: Boolean) {
        val chosen = if (included) state.value.chosen + calendar.id else state.value.chosen - calendar.id
        _state.update { it.copy(chosen = chosen) }
        if (!included) clearEvents() // Its events must not stay on screen while the others load again.
        defaults.string(PersonalEventSettings.calendarsKey).value = PersonalEventSettings.encode(chosen)
        if (!included) removeWidgetEvents()
        refresh()
        updateWidgets()
    }

    /** A screen shows the week of [day]; the timetable also prepares the weeks beside it for paging. */
    fun show(day: LocalDate, screen: UUID) {
        shown[screen] = listOf(-7, 0, 7).map { day.monday.addingDays(it) }.toSet()
        load(again = false)
    }

    fun hide(screen: UUID) {
        shown.remove(screen)
    }

    /** Reads the permission, the calendars and every shown week again. */
    fun refresh() = load(again = true)

    sealed interface WidgetEvents {
        /** The widgets show no personal events. */
        data object Off : WidgetEvents

        /** The calendars have not been read for these weeks yet. */
        data object Pending : WidgetEvents
        data class Events(val value: WidgetPersonalEvents) : WidgetEvents
    }

    /** The events of the widgets' weeks, given by their Mondays, as far as they have been read. */
    fun widgetEvents(weeks: Set<LocalDate>): WidgetEvents {
        val now = state.value
        val lost = accessKnown && now.access != PersonalEventsAccess.allowed
        if (!now.enabled || !now.showsInWidgets || now.chosen.isEmpty() || lost) return WidgetEvents.Off
        if (!accessKnown || !heldWeeks.containsAll(weeks)) return WidgetEvents.Pending
        widgetEventsRemoved = false
        val days = now.days.filter { (day, items) -> day.monday in weeks && items.isNotEmpty() }
        return WidgetEvents.Events(WidgetPersonalEvents(days, now.exactStyle, now.widgetPriority, now.chosen))
    }

    /** Reads the widgets' weeks, also when no screen shows them, such as in the background. */
    suspend fun prepareWidgetEvents(weeks: Set<LocalDate>) {
        widgetWeeks = weeks
        waitingSnapshots += 1
        try {
            load(again = false)
            var waited: Job? = null
            while (true) {
                val current = loading ?: break
                if (current == waited) break
                waited = current
                current.join()
            }
        } finally {
            waitingSnapshots -= 1
        }
    }

    private fun updateWidgets() {
        if (state.value.enabled && state.value.showsInWidgets) scheduleWidgetSnapshot()
    }

    /** Takes the names out of the snapshot at once: the next one may have to wait for school data. */
    private fun removeWidgetEvents() {
        if (widgetEventsRemoved) return
        widgetEventsRemoved = true
        removeWidgetPersonalEvents()
        scheduleWidgetSnapshot()
    }

    private fun load(again: Boolean) {
        val first = if (state.value.showsInWidgets) widgetWeeks else emptySet()
        val needed = shown.values.fold(first) { all, weeks -> all + weeks }
        if (!again && loadedWeeks.containsAll(needed)) {
            // A pending page replaces the whole map, including weeks we just returned to.
            if (!loadingWeeks.containsAll(needed)) loading?.cancel()
            return
        }
        loading?.cancel()
        loadingWeeks = needed
        if (!state.value.enabled) {
            observe(false)
            _state.update { it.copy(calendars = emptyList()) }
            clearEvents()
            loading = scope.launch {
                val current = source.access()
                currentCoroutineContext().ensureActive()
                accessKnown = true
                _state.update { it.copy(access = current) }
            }
            return
        }
        if (again) {
            loadedWeeks = emptySet()
            calendarsOutdated = true
        }
        loading = scope.launch {
            try {
                read(needed, state.value.chosen)
            } catch (_: PersonalEventsReadException) {
                // The events read last stay; the next refresh or page tries again.
            }
        }
    }

    private suspend fun hasAccess(): Boolean {
        val current = source.access()
        currentCoroutineContext().ensureActive()
        accessKnown = true
        _state.update { it.copy(access = current) }
        if (current == PersonalEventsAccess.allowed) return true
        loseAccess()
        return false
    }

    private suspend fun read(needed: Set<LocalDate>, chosen: Set<String>) {
        if (!hasAccess()) return
        observe(true)
        if (calendarsOutdated) {
            val available = source.calendars()
            currentCoroutineContext().ensureActive()
            calendarsOutdated = false
            _state.update { it.copy(calendars = available) }
        }
        // A calendar deleted in another app takes its events with it at once.
        val ids = chosen intersect state.value.calendars.map { it.id }.toSet()
        // At launch nothing has been read yet, but the widgets' file can still name the events of a deleted calendar.
        if (ids != chosen && (ids != readCalendars || (ids.isEmpty() && heldWeeks.isEmpty()))) {
            clearEvents()
            if (state.value.showsInWidgets) removeWidgetEvents()
        }
        val result = state.value.days.filterKeys { it.monday in loadedWeeks && it.monday in needed }.toMutableMap()
        val weeks = (loadedWeeks intersect needed).toMutableSet()
        if (ids.isNotEmpty()) {
            for (week in (needed - weeks).sorted()) {
                val start = week.dateInJapan() ?: continue
                val end = week.addingDays(7).dateInJapan() ?: continue
                // All-day events have no time zone; a day on each side covers every offset.
                val events = source.events(ids, start - margin, end + margin)
                currentCoroutineContext().ensureActive()
                for (offset in 0 until 7) {
                    val day = week.addingDays(offset)
                    result[day] = PersonalEventDay.items(events, day)
                }
                weeks.add(week)
            }
        }
        // The permission can be removed while the weeks load.
        if (!hasAccess()) return
        val days = state.value.days
        // Without a calendar there is nothing to read.
        val held: Set<LocalDate> = if (ids.isEmpty()) needed else weeks
        val changesWidgets = widgetWeeks.any { week ->
            (week in heldWeeks) != (week in held) || (0 until 7).any { offset ->
                val day = week.addingDays(offset)
                days[day].orEmpty() != result[day].orEmpty()
            }
        }
        loadedWeeks = weeks
        heldWeeks = held
        readCalendars = ids
        _state.update { it.copy(days = result) }
        if (changesWidgets && waitingSnapshots == 0) updateWidgets()
    }

    private fun loseAccess() {
        observe(false)
        _state.update { it.copy(calendars = emptyList()) }
        clearEvents()
        if (state.value.showsInWidgets) removeWidgetEvents()
    }

    private fun observe(value: Boolean) {
        if (observing == value) return
        observing = value
        if (value) {
            source.observe { calendarsChanged() }
        } else {
            changed?.cancel()
            source.observe(null)
        }
    }

    /** One synchronization reports many changes; they are read together. */
    private fun calendarsChanged() {
        scope.launch {
            changed?.cancel()
            if (!observing) return@launch
            changed = scope.launch {
                delay(changeDelayMillis)
                refresh()
            }
        }
    }

    private fun clearEvents() {
        loadedWeeks = emptySet()
        heldWeeks = emptySet()
        _state.update { it.copy(days = emptyMap()) }
    }

    private fun save(enabled: Boolean) {
        _state.update { it.copy(enabled = enabled) }
        defaults.boolean(PersonalEventSettings.enabledKey).value = enabled
    }

    private companion object {
        val margin: Duration = Duration.ofDays(1)
        const val changeDelayMillis = 500L
    }
}
