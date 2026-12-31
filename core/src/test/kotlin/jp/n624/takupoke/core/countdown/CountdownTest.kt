package jp.n624.takupoke.core.countdown

import java.text.NumberFormat
import java.time.Instant
import java.time.LocalDate
import java.util.Locale
import java.util.UUID
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.common.SchoolDate
import jp.n624.takupoke.core.common.addingDays
import jp.n624.takupoke.core.common.dateInJapan
import jp.n624.takupoke.core.common.daysUntil
import jp.n624.takupoke.core.common.schoolDate
import jp.n624.takupoke.core.common.schoolYear
import jp.n624.takupoke.core.common.storageJson
import jp.n624.takupoke.core.events.SchoolEventsPayload
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal fun day(value: String): LocalDate = SchoolDate(iso8601 = value)!!

internal fun dates(title: String, first: String, last: String = first) =
    CountdownDates(title, listOf(CountdownRange(day(first), day(last))))

class CountdownTest {
    @Test fun `event index reuses only equal payloads and tracks complete years`() {
        val cache = CountdownEventCache()
        fun event(id: String, title: String, date: String) = SchoolEventsPayload.IdentifiedEvent(
            eventId = id, title = title, tag = "", ranges = listOf(SchoolEventsPayload.Range(date, date)),
        )
        fun payload(title: String) =
            SchoolEventsPayload(2026, "fictional", null, listOf(event("b", title, "2026-06-01"), event("a", "架空予定A", "2026-05-01")))
        val legacy = SchoolEventsPayload("v1", 2025, "fictional", null, emptyList<SchoolEventsPayload.Event>())
        val first = cache.index(mapOf(2025 to legacy, 2026 to payload("架空予定B")))
        assertSame(first, cache.index(mapOf(2026 to payload("架空予定B"), 2025 to legacy)))
        assertEquals(setOf(2026), first.completeYears)
        assertEquals(listOf("架空予定A", "架空予定B"), first.events.map { it.dates.title })
        val changed = cache.index(mapOf(2025 to legacy, 2026 to payload("架空予定C")))
        assertEquals("架空予定C", changed.byReference[CountdownEventReference(2026, "b")]?.dates?.title)
        val empty = cache.index(mapOf(2025 to legacy))
        assertTrue(empty.events.isEmpty() && empty.completeYears.isEmpty() && empty.byReference.isEmpty())
    }

    @Test fun `uncertain dates are announced with their note and unreadable dates keep reservations`() {
        val preferences = CountdownPreferences(notifications = true, reminders = listOf(CountdownReminder(1, 20, 0)))
        val now = day("2032-06-01").dateInJapan()!!
        fun notice(availability: CountdownAvailability, replaced: Boolean = false) = CountdownNotice.planned(
            listOf(
                CountdownCard(
                    CountdownAutomatic.identity, "架空試験", dates("架空試験", "2032-06-07"), preferences, availability,
                    evidence = "fictional", sourceReplaced = replaced,
                ),
            ), now,
        ).firstOrNull()
        val certain = listOf(
            CountdownAvailability.available, CountdownAvailability.previousResult, CountdownAvailability.missingYear,
            CountdownAvailability.sourcePending, CountdownAvailability.sourceChecking, CountdownAvailability.sourceCheckFailed,
        )
        for (availability in certain) assertNull(assertNotNull(notice(availability), "$availability").caveat, "$availability")
        assertEquals(CountdownCaveat.dateMayHaveChanged, notice(CountdownAvailability.sourceDifference)?.caveat)
        assertEquals(CountdownCaveat.dateMayHaveChanged, notice(CountdownAvailability.previousResult, replaced = true)?.caveat)
        assertEquals(CountdownCaveat.changesUnconfirmed, notice(CountdownAvailability.changesUnavailable)?.caveat)
        assertEquals(CountdownCaveat.changesUnconfirmed, notice(CountdownAvailability.changesUnconfirmed)?.caveat)
        assertEquals(CountdownCaveat.dateMayHaveChanged, notice(CountdownAvailability.changesUnconfirmed, replaced = true)?.caveat)
        assertNull(notice(CountdownAvailability.missingEvent))
        for (availability in listOf(
            CountdownAvailability.loading, CountdownAvailability.notAnalysed, CountdownAvailability.analysisFailed,
            CountdownAvailability.changesUnavailable, CountdownAvailability.missingYear,
        )) assertTrue(availability.keepsReservations, "$availability")
        for (availability in listOf(
            CountdownAvailability.missingEvent, CountdownAvailability.noClass, CountdownAvailability.noExam,
            CountdownAvailability.noDocument, CountdownAvailability.expired,
        )) assertFalse(availability.keepsReservations, "$availability")

        val school = CountdownNoticeTarget(CountdownAutomatic.identity, "2032:fictional")
        val reminder = preferences.reminders.single()
        val keys = setOf(reminder.key)
        fun keeps(target: CountdownNoticeTarget, isPrivate: Boolean, keys: Set<String>) =
            CountdownNotice.keepsSchoolExam(CountdownNotice.identifier(target, isPrivate, reminder), keys)
        assertTrue(keeps(school, false, keys))
        assertFalse(keeps(school, false, setOf("7-20-0")))
        assertFalse(keeps(school, true, keys))
        assertFalse(keeps(school.copy(id = UUID.randomUUID()), false, keys))
    }

    @Test fun `phases cover a leap day, the year boundary and split ranges`() {
        val split = CountdownDates(
            "架空の分割試験",
            listOf(CountdownRange(day("2032-02-27"), day("2032-02-27")), CountdownRange(day("2032-03-01"), day("2032-03-02"))),
        )
        assertTrue(split.valid)
        val before = day("2032-02-26").dateInJapan(23, 59)!!
        assertEquals(CountdownPhase.Upcoming(1), split.phase(before.schoolDate))
        assertEquals(CountdownPhase.FirstDay, split.phase(before.plusSeconds(60).schoolDate))
        assertEquals(CountdownPhase.InProgress, split.phase(day("2032-02-29")))
        assertTrue(split.ranges.none { day("2032-02-29") in it.start..it.end })
        assertEquals(CountdownPhase.LastDay, split.phase(day("2032-03-02")))
        assertEquals(CountdownPhase.Finished, split.phase(day("2032-03-03")))
        assertEquals(CountdownPhase.Upcoming(1), dates("架空予定", "2032-04-01").phase(day("2032-03-31")))
        assertEquals(CountdownPhase.Today, dates("架空予定", "2032-01-01").phase(day("2032-01-01")))
        assertEquals(2, day("2031-12-31").daysUntil(day("2032-01-02")))
    }

    @Test fun `home filtering and progress do not depend on a reservation`() {
        val today = day("2032-03-26")
        val options = CountdownPreferences(showsOnHome = false, lookahead = CountdownLookahead.week, notifications = true)
        val shown = options.copy(showsOnHome = true)
        fun card(title: String, dates: CountdownDates, preferences: CountdownPreferences) =
            CountdownCard(UUID.randomUUID(), title, dates, preferences, CountdownAvailability.available)
        val hidden = card("非表示", dates("非表示", "2032-04-04"), options)
        val active = card("期間中", dates("期間中", "2032-03-25", "2032-03-28"), shown)
        val upcoming = (1..4).map { offset ->
            val start = today.addingDays(offset)
            card("架空$offset", CountdownDates("架空$offset", listOf(CountdownRange(start, start))), shown)
        }
        assertEquals(
            listOf(active.id, upcoming[0].id, upcoming[1].id),
            CountdownCard.home(upcoming.reversed() + listOf(hidden, active), today).map { it.id },
        )
        assertTrue(CountdownNotice.planned(listOf(hidden) + upcoming, today.dateInJapan()!!).any { it.targetID == hidden.id })
        val next = dates("架空予定", "2032-04-01")
        assertEquals(CountdownProgress.Hidden, next.progress(null, today))
        assertEquals(CountdownProgress.Invalid, next.progress(next.start, today))
        assertEquals(CountdownProgress.Value(5.0 / 11), next.progress(day("2032-03-21"), today))
        assertEquals(CountdownProgress.Value(1.0), next.progress(today, next.start))
        assertEquals(CountdownProgress.Hidden, next.progress(day("2032-03-29"), today))
        assertEquals(CountdownProgress.Value(0.0), next.progress(today, today))
    }

    @Test fun `notice index requires current evidence even for the same target`() {
        val date = dates("架空予定A", "2032-10-01")
        val card = CountdownCard(
            UUID.randomUUID(), date.title, date, CountdownPreferences(), CountdownAvailability.available,
            reference = CountdownEventReference(2032, "fictional"),
        )
        val index = mapOf(card.noticeTarget to card)
        assertTrue(CountdownNotice.matchesIndex(index, listOf(card)))
        val renewed = card.copy(availability = CountdownAvailability.sourcePending)
        assertFalse(CountdownNotice.matchesIndex(index, listOf(renewed)))
        assertFalse(CountdownNotice.matchesIndex(index, emptyList()))
    }

    @Test fun `deadline and source difference apply only to their own targets`() {
        val target = dates("架空予定", "2032-10-01")
        val options = CountdownPreferences(
            notifications = true, reminders = listOf(CountdownReminder(0, 20, 0), CountdownReminder(1, 20, 0)),
        )
        val expiry = SchoolDataPeriod(day("2032-09-20")).endsAt
        assertEquals(day("2032-10-01").dateInJapan(), expiry)
        fun card(availability: CountdownAvailability) = CountdownCard(UUID.randomUUID(), target.title, target, options, availability)
        val restricted = card(CountdownAvailability.available).copy(expiry = expiry, evidence = "opaque")
        val difference = card(CountdownAvailability.sourceDifference).copy(reference = CountdownEventReference(2032, "fictional"))
        val personal = card(CountdownAvailability.available)
        val now = day("2032-09-25").dateInJapan()!!
        val plan = CountdownNotice.planned(listOf(restricted, difference, personal), now)
        assertEquals(2, plan.count { it.targetID == personal.id })
        val privateNotices = plan.filter { it.targetID == restricted.id }
        assertEquals(listOf(day("2032-09-30").dateInJapan(20)), privateNotices.map { it.fireAt })
        assertTrue(privateNotices.all { it.identifier.startsWith(CountdownNotice.privatePrefix) && it.expiresAt == expiry })
        assertEquals(
            listOf(CountdownCaveat.dateMayHaveChanged, CountdownCaveat.dateMayHaveChanged),
            plan.filter { it.targetID == difference.id }.map { it.caveat },
        )
        assertTrue(plan.none { it.targetID != difference.id && it.caveat != null })
        assertEquals(plan, CountdownNotice.planned(listOf(personal, difference, restricted), now))
        assertTrue(CountdownNotice.planned(listOf(personal), target.start.dateInJapan(20)!!).isEmpty())
    }

    @Test fun `automatic class exam reserves every day without replacing the card of today`() {
        val expiry = day("2032-10-01").dateInJapan()
        val reminders = listOf(CountdownReminder(7, 20, 0), CountdownReminder(1, 20, 0), CountdownReminder(0, 8, 0))
        fun exam(date: String, evidence: String) = CountdownCard(
            CountdownAutomatic.identity, "架空試験", dates("架空試験", date),
            CountdownPreferences(notifications = true, reminders = reminders), CountdownAvailability.available,
            expiry = expiry, evidence = evidence,
        )
        val exams = listOf("2032-06-07", "2032-06-08", "2032-06-09").map { exam(it, "fictional-$it") }
        val early = day("2032-05-31").dateInJapan(19)!!
        val first = CountdownNotice.planned(CountdownAutomaticCards(exams).notificationTargets, early)
        assertEquals(9, first.size)
        assertEquals(9, first.map { it.identifier }.toSet().size)
        assertEquals(exams.map { it.noticeTarget }.toSet(), first.map { it.target }.toSet())
        assertTrue(first.all { it.identifier.startsWith(CountdownNotice.privatePrefix) })
        exams.forEachIndexed { index, exam ->
            val start = exam.dates!!.start
            assertEquals(reminders.map { it.fireDate(start) }, first.filter { it.target == exam.noticeTarget }.map { it.fireAt })
            val today = CountdownAutomaticCards(exams.drop(index))
            assertEquals(exam, today.displayed)
            val upcoming = CountdownNotice.planned(today.notificationTargets, start.dateInJapan(19)!!)
            if (index + 1 < exams.size) {
                assertTrue(upcoming.any { it.target == exams[index + 1].noticeTarget && it.fireAt == start.dateInJapan(20) })
            }
        }
        val changed = exam("2032-06-08", "fictional-changed")
        val updated = CountdownNotice.planned(CountdownAutomaticCards(listOf(exams[0], changed)).notificationTargets, early)
        assertEquals(setOf(exams[0].noticeTarget, changed.noticeTarget), updated.map { it.target }.toSet())
        val others = first.filter { it.target != exams[0].noticeTarget }.map { it.identifier }.toSet()
        assertTrue(updated.none { it.identifier in others })
    }

    @Test fun `school automatic plans later periods and honors fixed events while a source is unconfirmed`() {
        val date = day("2032-06-03")
        fun event(key: String, start: String, end: String, availability: CountdownAvailability = CountdownAvailability.available) =
            CountdownCard(
                CountdownAutomatic.identity, "架空試験期間", dates("架空試験期間", start, end),
                CountdownPreferences(notifications = true), availability, reference = CountdownEventReference(date.schoolYear, key),
            )
        val active = event("fictional-active", "2032-06-01", "2032-06-07")
        val next = event("fictional-next", "2032-06-10", "2032-06-12")
        val fixedEvent = event("fictional-fixed", "2032-06-16", "2032-06-17")
        val pending = event("fictional-pending", "2032-06-24", "2032-06-25", CountdownAvailability.sourcePending)
        val fixed = fixedEvent.copy(id = UUID.randomUUID(), preferences = CountdownPreferences(notifications = false))
        val assessment = CountdownAutomaticCards(listOf(active, next, fixedEvent, pending), setOf(fixed.reference!!))
        assertEquals(active, assessment.displayed)
        val notices = CountdownNotice.planned(assessment.notificationTargets + fixed, date.dateInJapan(19)!!)
        assertEquals(listOf(next, next, pending, pending).map { it.noticeTarget }, notices.map { it.target })
        assertEquals(date.dateInJapan(20), notices.first().fireAt)
        assertTrue(notices.none { it.identifier.startsWith(CountdownNotice.privatePrefix) })
        val fixedFirst = CountdownAutomaticCards(listOf(active, next), setOf(active.reference!!))
        assertNull(fixedFirst.displayed)
        assertEquals(listOf(next), fixedFirst.notificationTargets)
    }

    @Test fun `startup holds only automatic class reservations of the same selection`() {
        val scope = "fictional-current-class"
        val classCard = CountdownCard(
            CountdownAutomatic.identity, "架空試験", dates("架空試験", "2032-06-07"), CountdownPreferences(notifications = true),
            CountdownAvailability.available, expiry = day("2032-10-01").dateInJapan(), evidence = "fictional-exam", classScope = scope,
        )
        val personal = CountdownCard(
            UUID.randomUUID(), classCard.title, classCard.dates, classCard.preferences, CountdownAvailability.available,
        )
        val notices = CountdownNotice.planned(listOf(classCard, personal), day("2032-05-31").dateInJapan(19)!!)
        val planned = notices.first { it.target == classCard.noticeTarget }
        val other = notices.first { it.target == personal.noticeTarget }
        assertEquals(scope, planned.classScope)
        val active = CountdownReminder.defaults.map { it.key }.toSet()
        fun holds(identifier: String, stored: String?, current: String, legacy: Boolean, keys: Set<String> = active) =
            CountdownNotice.keepsClassExam(identifier, stored, current, keys, legacy)
        assertTrue(holds(planned.identifier, planned.classScope, scope, false))
        assertFalse(holds(planned.identifier, planned.classScope, scope, false, setOf("1-20-0")))
        assertFalse(holds(planned.identifier, planned.classScope, "fictional-other-class", true))
        assertFalse(holds(other.identifier, null, scope, true))
        val legacyID = "${CountdownNotice.privatePrefix}${CountdownAutomatic.identity}.7-20-0"
        assertTrue(holds(legacyID, null, scope, true))
        assertFalse(holds(legacyID, null, "fictional-other-class", false))
    }

    @Test fun `reminder days require a complete value in range`() {
        val locale = Locale.JAPAN
        var edits = CountdownReminderDayEdits()
        fun enter(text: String, locale: Locale): Int? {
            val (next, days) = edits.enter(text, 0, locale)
            edits = next
            return days
        }
        for (input in listOf("", " ", "7a", "77.2", "111,2", "365001", "-1", "9".repeat(30))) {
            assertNull(enter(input, locale), input)
            edits = edits.endEditing(0)
            assertEquals(input, edits.text(0))
            assertTrue(edits.hasInvalidInput)
        }
        for ((input, days) in listOf("0" to 0, "7" to 7, "７" to 7, "365000" to 365_000, "365,000" to 365_000)) {
            assertEquals(days, enter(input, locale))
            assertEquals(input, edits.text(0))
            assertFalse(edits.hasInvalidInput)
            edits = edits.endEditing(0)
            assertNull(edits.text(0))
        }
        val arabic = Locale.forLanguageTag("ar-EG")
        assertEquals(365_000, enter(NumberFormat.getIntegerInstance(arabic).format(365_000), arabic))
    }

    @Test fun `non finite localized reminder values stay invalid`() {
        for (locale in listOf(Locale.US, Locale.JAPAN, Locale.forLanguageTag("ar-EG"))) {
            val format = NumberFormat.getIntegerInstance(locale)
            for (number in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
                val input = format.format(number)
                val (edits, days) = CountdownReminderDayEdits().enter(input, 0, locale)
                assertNull(days)
                assertTrue(edits.hasInvalidInput)
                assertEquals(input, edits.endEditing(0).text(0))
            }
        }
    }

    @Test fun `editor drafts restore unfinished rows and pending exam changes`() {
        val edits = CountdownReminderDayEdits().enter("", 0).first.enter("07", 1).first
        val rows = CountdownReminderDayEdits.serializer()
        assertEquals(edits, storageJson.decodeFromString(rows, storageJson.encodeToString(rows, edits)))
        val key = CountdownExamProgressKey.ClassDay("a".repeat(64), day("2032-06-07"))
        val origin = CountdownOriginEdit.serializer()
        for (edit in listOf(
            CountdownOriginEdit.Change(key, day("2032-06-01"), useUnlinked = true),
            CountdownOriginEdit.Change(key, null, useUnlinked = false),
            CountdownOriginEdit.DiscardUnlinked,
        )) {
            assertEquals(edit, storageJson.decodeFromString(origin, storageJson.encodeToString(origin, edit)))
        }
    }

    @Test fun `removing a reminder keeps the unfinished text of the other rows`() {
        var edits = CountdownReminderDayEdits().enter("0", 0).first.enter("", 1).first.enter("7", 2).first
        edits = edits.remove(0)
        assertEquals("", edits.text(0))
        assertEquals("7", edits.text(1))
        assertNull(edits.text(2))
        assertTrue(edits.hasInvalidInput)
        edits = edits.remove(0)
        assertEquals("7", edits.text(0))
        assertFalse(edits.hasInvalidInput)
    }
}
