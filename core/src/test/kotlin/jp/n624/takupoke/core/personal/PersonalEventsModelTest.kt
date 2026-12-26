package jp.n624.takupoke.core.personal

import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import jp.n624.takupoke.core.common.MemoryPreferences
import jp.n624.takupoke.core.common.dateInJapan
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/** The calendar link with fictional calendars. */
@OptIn(ExperimentalCoroutinesApi::class)
class PersonalEventsModelTest {
    private val monday = LocalDate.of(2026, 12, 21)
    private val first = PersonalCalendar("a", "架空カレンダーA", "架空アカウント", "1")
    private val second = PersonalCalendar("b", "架空カレンダーB", "架空アカウント", "1")

    private class Source(val asynchronous: Boolean, var current: PersonalEventsAccess, var available: List<PersonalCalendar>) : PersonalEventSource {
        var answer = PersonalEventsAccess.allowed
        var requests = 0
        var reads = 0
        var fails = false
        var title = "架空面談"
        var onChange: (() -> Unit)? = null

        override suspend fun access() = current

        override suspend fun requestAccess(): PersonalEventsAccess {
            requests += 1
            current = answer
            return answer
        }

        override suspend fun calendars(): List<PersonalCalendar> {
            if (fails) throw PersonalEventsReadException()
            reads += 1
            return available
        }

        override suspend fun events(calendars: Set<String>, start: Instant, end: Instant): List<PersonalEvent> {
            if (asynchronous) delay(1)
            if (fails) throw PersonalEventsReadException()
            val from = LocalDate.of(2026, 12, 21).dateInJapan(9)!!
            return calendars.sorted().map { id ->
                PersonalEvent("$id|1", "$title$id", id, null, PersonalEvent.Span.Timed(from, from.plusSeconds(3600)))
            }
        }

        override fun observe(onChange: (() -> Unit)?) {
            this.onChange = onChange
        }
    }

    private class Setup(scope: CoroutineScope, val source: Source, val defaults: MemoryPreferences = MemoryPreferences()) {
        var scheduled = 0
        var removed = 0
        val model = PersonalEventsModel(source, defaults, scope, { scheduled += 1 }, { removed += 1 })
        fun titles(day: LocalDate) = model.state.value.items(day).map { it.event.title }
    }

    private fun bothResponses(test: suspend TestScope.(() -> Source) -> Unit) {
        for (asynchronous in listOf(true, false)) runTest {
            test { Source(asynchronous, PersonalEventsAccess.notDetermined, listOf(first, second)) }
        }
    }

    @Test fun startsOffWithoutAskingOrReading() = bothResponses { source ->
        val setup = Setup(this, source())
        setup.model.show(monday, UUID.randomUUID())
        advanceUntilIdle()
        val state = setup.model.state.value
        assertFalse(state.enabled || state.active || state.showsOnHome || state.showsInWidgets)
        assertTrue(state.showsInTimetable)
        assertEquals(0, setup.source.requests + setup.source.reads)
        assertNull(setup.source.onChange)
        assertEquals(PersonalEventsModel.WidgetEvents.Off, setup.model.widgetEvents(setOf(monday)))
    }

    @Test fun showsOnlyChosenCalendarsAndForgetsThemWhenTurnedOff() = bothResponses { source ->
        val setup = Setup(this, source())
        val model = setup.model
        model.show(monday, UUID.randomUUID())
        model.setEnabled(true)
        assertTrue(model.state.value.requesting)
        advanceUntilIdle()
        assertEquals(1, setup.source.requests)
        assertEquals(listOf(first, second), model.state.value.calendars)
        assertTrue(setup.titles(monday).isEmpty())
        model.choose(first, true)
        advanceUntilIdle()
        assertEquals(listOf("架空面談a"), setup.titles(monday))
        assertTrue(model.state.value.timetableRevision(monday).isNotEmpty())
        model.choose(first, false)
        assertTrue(model.state.value.days.isEmpty())
        model.choose(second, true)
        advanceUntilIdle()
        assertEquals(listOf("架空面談b"), setup.titles(monday))
        model.setEnabled(false)
        assertTrue(model.state.value.days.isEmpty())
        advanceUntilIdle()
        assertNull(setup.source.onChange)
        // The choice of calendars stays for the next time.
        assertEquals(setOf("b"), Setup(this, source(), setup.defaults).model.state.value.chosen)
    }

    @Test fun refusalLeavesTheLinkOffAndCanBeAskedAgain() = bothResponses { source ->
        val setup = Setup(this, source().apply { answer = PersonalEventsAccess.denied })
        setup.model.setEnabled(true)
        advanceUntilIdle()
        assertFalse(setup.model.state.value.enabled)
        assertEquals(PersonalEventsAccess.denied, setup.model.state.value.access)
        setup.source.answer = PersonalEventsAccess.allowed
        setup.model.setEnabled(true)
        advanceUntilIdle()
        assertTrue(setup.model.state.value.enabled)
    }

    @Test fun readsChangesOfOtherAppsAndKeepsTheLastEventsWhenReadingFails() = bothResponses { source ->
        val setup = Setup(this, source())
        setup.model.show(monday, UUID.randomUUID())
        setup.model.setEnabled(true)
        advanceUntilIdle()
        setup.model.choose(first, true)
        advanceUntilIdle()
        val reads = setup.source.reads
        setup.source.title = "架空通院"
        repeat(5) { setup.source.onChange?.invoke() }
        advanceUntilIdle()
        assertEquals(listOf("架空通院a"), setup.titles(monday))
        assertEquals(reads + 1, setup.source.reads)
        setup.source.fails = true
        setup.model.refresh()
        advanceUntilIdle()
        assertEquals(listOf("架空通院a"), setup.titles(monday))
        setup.source.fails = false
        setup.source.title = "架空講習"
        setup.model.refresh()
        advanceUntilIdle()
        assertEquals(listOf("架空講習a"), setup.titles(monday))
    }

    @Test fun returningToACachedWeekKeepsItsEventsAfterAPendingRead() = bothResponses { source ->
        val setup = Setup(this, source())
        val screen = UUID.randomUUID()
        setup.model.show(monday, screen)
        setup.model.setEnabled(true)
        advanceUntilIdle()
        setup.model.choose(first, true)
        advanceUntilIdle()
        assertEquals(listOf("架空面談a"), setup.titles(monday))

        setup.model.show(monday.plusWeeks(3), screen)
        runCurrent()
        setup.model.show(monday, screen)
        advanceUntilIdle()
        assertEquals(listOf("架空面談a"), setup.titles(monday))
    }

    @Test fun aRemovedPermissionOrCalendarTakesTheEventsAway() = bothResponses { source ->
        val setup = Setup(this, source())
        setup.model.show(monday, UUID.randomUUID())
        setup.model.setEnabled(true)
        advanceUntilIdle()
        setup.model.choose(first, true)
        setup.model.showsInWidgets = true
        advanceUntilIdle()
        setup.model.prepareWidgetEvents(setOf(monday))
        assertIs<PersonalEventsModel.WidgetEvents.Events>(setup.model.widgetEvents(setOf(monday)))
        setup.source.available = listOf(second)
        setup.model.refresh()
        advanceUntilIdle()
        assertTrue(setup.titles(monday).isEmpty())
        assertEquals(1, setup.removed)
        setup.source.available = listOf(first, second)
        setup.model.refresh()
        advanceUntilIdle()
        assertIs<PersonalEventsModel.WidgetEvents.Events>(setup.model.widgetEvents(setOf(monday)))
        setup.source.current = PersonalEventsAccess.denied
        setup.model.refresh()
        advanceUntilIdle()
        assertTrue(setup.model.state.value.days.isEmpty())
        assertEquals(2, setup.removed)
        assertEquals(PersonalEventsModel.WidgetEvents.Off, setup.model.widgetEvents(setOf(monday)))
    }

    @Test fun theWidgetsReadTheirWeeksWithoutAScreenAndLoseTheNamesAtOnce() = bothResponses { source ->
        val defaults = MemoryPreferences()
        defaults.boolean(PersonalEventSettings.enabledKey).value = true
        defaults.boolean(PersonalEventSettings.showsInWidgetsKey).value = true
        defaults.string(PersonalEventSettings.calendarsKey).value = PersonalEventSettings.encode(setOf("a"))
        val setup = Setup(this, source().apply { current = PersonalEventsAccess.allowed }, defaults)
        assertEquals(PersonalEventsModel.WidgetEvents.Pending, setup.model.widgetEvents(setOf(monday)))
        setup.model.prepareWidgetEvents(setOf(monday))
        val events = assertIs<PersonalEventsModel.WidgetEvents.Events>(setup.model.widgetEvents(setOf(monday))).value
        assertEquals(setOf(monday), events.days.keys)
        assertEquals(setOf("a"), events.calendars)
        assertEquals(0, setup.scheduled)
        setup.model.showsInWidgets = false
        assertEquals(1, setup.removed)
        assertEquals(PersonalEventsModel.WidgetEvents.Off, setup.model.widgetEvents(setOf(monday)))
    }
}
