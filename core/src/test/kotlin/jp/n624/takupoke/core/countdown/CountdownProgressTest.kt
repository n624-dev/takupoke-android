package jp.n624.takupoke.core.countdown

import java.time.LocalDate
import jp.n624.takupoke.core.common.previousMonth
import jp.n624.takupoke.core.common.schoolYear
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CountdownProgressTest {
    private fun announcement(
        id: String, first: String, title: String = "試験発表", tag: String = "行事メモ", extra: List<String> = emptyList(),
    ) = CountdownPublicEvent(
        CountdownEventReference(day(first).schoolYear, id),
        CountdownDates(title, (listOf(first) + extra).map { CountdownRange(day(it), day(it)) }), tag,
    )

    private fun announced(event: CountdownPublicEvent) = CountdownProgressOrigin.Announcement(event.dates.start, event.reference)

    @Test fun `exam announcement uses the clamped calendar month and the first day`() {
        val exam = day("2032-03-31")
        val lower = announcement("lower", "2032-02-29")
        val candidates = listOf(
            announcement("too-early", "2032-02-28"), lower, announcement("same-day", "2032-03-31"),
            announcement("stronger-sounding", "2032-03-30", title = "国家試験発表"),
            announcement("return", "2032-03-29", title = "試験返却日"), announcement("after", "2032-04-01"),
        )
        assertEquals(day("2032-02-29"), exam.previousMonth())
        assertEquals(day("2031-02-28"), day("2031-03-31").previousMonth())
        assertEquals(day("2031-12-31"), day("2032-01-31").previousMonth())
        assertEquals(announced(lower), CountdownProgressOrigin.announcement(exam, candidates, setOf(2031)))
        val recent = announcement("tie-a", "2032-03-21", title = " \n試験発表\t", extra = listOf("2032-03-24"))
        val tie = announcement("tie-b", "2032-03-21")
        assertEquals(announced(recent), CountdownProgressOrigin.announcement(exam, candidates + tie + recent, setOf(2031)))
    }

    @Test fun `exam announcement distinguishes unconfirmed years and complete absence`() {
        val exam = day("2032-04-15")
        val older = announcement("early", "2032-03-25")
        val recent = announcement("late", "2032-04-09")
        fun origin(
            events: List<CountdownPublicEvent>, years: Set<Int>,
            coverage: CountdownAnnouncementCoverage = CountdownAnnouncementCoverage.missing, before: LocalDate = exam,
        ) = CountdownProgressOrigin.announcement(before, events, years) { coverage }
        assertEquals(CountdownProgressOrigin.Pending, origin(listOf(older), setOf(2031)))
        assertEquals(CountdownProgressOrigin.Checking, origin(listOf(older), setOf(2031), CountdownAnnouncementCoverage.checking))
        assertEquals(
            CountdownProgressOrigin.Unavailable, origin(listOf(older), setOf(2031), CountdownAnnouncementCoverage.unavailable),
        )
        assertEquals(CountdownProgressOrigin.Pending, origin(emptyList(), setOf(2032)))
        assertEquals(CountdownProgressOrigin.Unset, origin(emptyList(), setOf(2031, 2032)))
        assertEquals(announced(recent), origin(listOf(older, recent), setOf(2032)))
        assertEquals(announced(older), origin(listOf(older), setOf(2031), before = day("2032-04-01")))
    }

    @Test fun `class progress shares only an unambiguous exam period`() {
        val scope = "a".repeat(64)
        val exam = announcement("exam", "2032-06-01", "架空の前期試験", "テスト", listOf("2032-06-04"))
        val overlap = announcement("overlap", "2032-06-04", "架空の別試験", "テスト")
        val first = CountdownExamProgressKey.forClass(scope, day("2032-06-01"), listOf(exam))
        val later = CountdownExamProgressKey.forClass(scope, day("2032-06-04"), listOf(exam))
        assertEquals(first, later)
        assertNotEquals(later.first, CountdownExamProgressKey.forClass("b".repeat(64), day("2032-06-04"), listOf(exam)).first)
        for ((date, events) in listOf("2032-06-02" to listOf(exam), "2032-06-04" to listOf(exam, overlap))) {
            val target = day(date)
            assertEquals<Pair<CountdownExamProgressKey, LocalDate>>(
                CountdownExamProgressKey.ClassDay(scope, target) to target,
                CountdownExamProgressKey.forClass(scope, target, events),
            )
        }
    }

    @Test fun `migration binds only the supplied target and keeps the preferences`() {
        val first = CountdownExamProgressKey.School(CountdownEventReference(2032, "exam-a"))
        val second = CountdownExamProgressKey.School(CountdownEventReference(2032, "exam-b"))
        val date = day("2032-05-01")
        val old = CountdownLibrary(
            version = 1,
            automatic = CountdownAutomatic(
                preferences = CountdownPreferences(progressStart = date, notifications = true, lookahead = CountdownLookahead.month),
            ),
        )
        assertFalse(old.canMigrateProgress(CountdownAvailability.loading))
        assertTrue(old.canMigrateProgress(CountdownAvailability.available))
        assertTrue(old.canMigrateProgress(null))
        val (migrated, entry) = old.migrateProgress(first)
        assertNull(entry)
        assertFalse(migrated.canMigrateProgress(CountdownAvailability.available))
        assertEquals(listOf(CountdownCustomProgress(first, date)), migrated.automatic.customOrigins)
        assertTrue(migrated.automatic.preferences.showsProgress)
        assertNull(migrated.automatic.preferences.progressStart)
        assertEquals(CountdownLookahead.month, migrated.automatic.preferences.lookahead)
        assertTrue(migrated.automatic.preferences.notifications)
        assertEquals(migrated, migrated.migrateProgress(second).first)

        val unresolved = old.migrateProgress(null).first.migrateProgress(second).first
        assertEquals(date, unresolved.automatic.unlinkedProgressStart)
        assertNull(unresolved.automatic.customOrigins)
        assertFalse(CountdownLibrary(version = 1).migrateProgress(first).first.automatic.preferences.showsProgress)
    }

    @Test fun `custom origin follows the exam without changing the reminder dates`() {
        val first = CountdownExamProgressKey.School(CountdownEventReference(2032, "exam-a"))
        val second = CountdownExamProgressKey.School(CountdownEventReference(2032, "exam-b"))
        val origin = day("2032-05-10")
        val entries = CountdownCustomProgress.replacing(first, origin, emptyList())
        assertEquals(origin, entries.first { it.key == first }.date)
        assertNull(entries.firstOrNull { it.key == second })
        val moved = day("2032-06-03")
        val before = CountdownCard(
            CountdownAutomatic.identity, "架空の試験", dates("架空の試験", "2032-06-03"),
            CountdownPreferences(notifications = true, progressEnabled = true), CountdownAvailability.available,
        )
        val card = before.copy(examProgress = CountdownExamProgress(first, moved, CountdownProgressOrigin.Custom(origin)))
        assertEquals(CountdownProgress.Value(0.0), card.progress(origin))
        assertEquals(CountdownProgress.Value(1.0), card.progress(moved))
        assertEquals(before.noticeTarget, card.noticeTarget)
        assertEquals(before.preferences.reminders, card.preferences.reminders)
    }
}
