package jp.n624.takupoke.core.common

import java.time.Instant
import java.time.LocalDate
import jp.n624.takupoke.core.changes.ChangeAnalysis
import jp.n624.takupoke.core.changes.ChangeNormalizer
import jp.n624.takupoke.core.changes.ChangeParseAttempt
import jp.n624.takupoke.core.changes.ChangeParseError
import jp.n624.takupoke.core.changes.date
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer

class SchoolDateTest {
    private fun date(value: String): LocalDate = requireNotNull(SchoolDate(iso8601 = value))

    @Test fun strictCivilDateParsingAcrossLeapAndSchoolYearBoundary() {
        assertEquals("2032-02-29", SchoolDate(iso8601 = "2032-02-29")?.iso8601)
        listOf("2033-02-29", "2033-04-31", "2033-4-01", "2033/04/01", "2033-04-01T00:00:00Z", "２０３３-04-01", "0000-01-01")
            .forEach { assertNull(SchoolDate(iso8601 = it), it) }
        assertEquals(2026, date("2027-03-31").schoolYear)
        assertEquals(2027, date("2027-04-01").schoolYear)
        assertEquals(date("2032-02-29"), date("2032-03-31").previousMonth())
        assertNull(date("0001-01-05").previousMonth())
    }

    @Test fun applicabilityBoundariesAndOverlap() {
        val start = date("2033-04-01")
        val end = date("2033-10-01")
        val first = SchoolDateRange(start, end)
        assertTrue(start in first)
        assertTrue(date("2033-09-30") in first)
        assertFalse(end in first)
        assertNull(SchoolDateRange.orNull(end, start))
        assertNull(SchoolDateRange.orNull(start, start))
        val following = SchoolDateRange(end, date("2034-04-01"))
        assertFalse(first.overlaps(following))
        assertTrue(first.overlaps(SchoolDateRange(date("2033-09-30"), following.endExclusive)))
    }

    @Test fun weekNavigationAcrossYearBoundary() {
        val wednesday = date("2033-12-28")
        assertEquals("2033-12-26", wednesday.monday.iso8601)
        assertEquals("2034-01-02", wednesday.monday.addingDays(7).iso8601)
        assertEquals(6, date("2033-12-31").schoolWeekday)
        assertEquals(7, date("2034-01-01").schoolWeekday)
        assertEquals("2033-12-26", date("2033-12-30").displayWeekStart.iso8601)
        assertEquals("2034-01-02", date("2033-12-31").displayWeekStart.iso8601)
        assertEquals("2034-01-02", date("2034-01-01").displayWeekStart.iso8601)
        assertEquals(-4, date("2034-01-01").daysUntil(wednesday))
    }

    @Test fun retentionPeriodsChangeInOctoberAndAprilInJapan() {
        fun period(value: String) = SchoolDataPeriod.current(Instant.parse(value))
        assertNotEquals(period("2032-09-30T14:59:59Z"), period("2032-09-30T15:00:00Z"))
        assertNotEquals(period("2033-03-31T14:59:59Z"), period("2033-03-31T15:00:00Z"))
        assertEquals(period("2032-12-31T14:59:59Z"), period("2032-12-31T15:00:00Z"))
        assertEquals(SchoolDataPeriod(2032, 2), period("2033-01-01T00:00:00Z"))
        assertEquals(Instant.parse("2033-03-31T15:00:00Z"), SchoolDataPeriod(2032, 2).endsAt)
        assertEquals(Instant.parse("2032-09-30T15:00:00Z"), SchoolDataPeriod(2032, 1).endsAt)
    }

    @Test fun datesAreSavedAsTextAndUsableAsKeys() {
        val serializer = MapSerializer(LocalDateSerializer, String.serializer())
        val text = storageJson.encodeToString(serializer, mapOf(date("2033-04-01") to "架空"))
        assertEquals("""{"2033-04-01":"架空"}""", text)
        assertEquals(mapOf(date("2033-04-01") to "架空"), storageJson.decodeFromString(serializer, text))
        assertFailsWith<SerializationException> { storageJson.decodeFromString(LocalDateSerializer, "\"2033-02-29\"") }
        val instant = Instant.parse("2033-04-01T01:02:03.456Z")
        assertEquals(instant, storageJson.decodeFromString(InstantSerializer, storageJson.encodeToString(InstantSerializer, instant)))
        assertFailsWith<SerializationException> { storageJson.decodeFromString(InstantSerializer, "\"2033\"") }
    }

    @Test fun automaticYearAndExplicitYearUseDifferentRules() {
        val march = date("2027-03-31")
        assertEquals(2026, ChangeNormalizer.effectiveSchoolYear(null, march))
        assertEquals(2027, ChangeNormalizer.effectiveSchoolYear("", date("2027-04-01")))
        assertEquals(2032, ChangeNormalizer.effectiveSchoolYear("2032", march))
        assertEquals("2027-03-31", ChangeNormalizer.date("3/31", march.schoolYear))
        assertTrue(date("2033-12-31") < date("2034-01-01"))
        val today = date("2031-03-01")
        for (text in listOf("203", "1899", "9999", "架空", "+2032", "２０３２")) {
            assertNull(ChangeNormalizer.effectiveSchoolYear(text, today), text)
        }
        for ((text, year) in mapOf("" to 2030, "  " to 2030, "1900" to 1900, "9998" to 9998, " 2032 " to 2032)) {
            assertEquals(year, ChangeNormalizer.effectiveSchoolYear(text, today), text)
        }
    }

    @Test fun invalidYearsNeverMatchOrTriggerReanalysis() {
        val failure = ChangeParseAttempt(
            Instant.EPOCH, "fictional", 2032, ChangeParseError(ChangeParseError.Code.date), ChangeAnalysis.parserVersion,
        )
        for (year in listOf(null, 203, 1899, 9999)) {
            assertFalse(failure.matches("fictional", year))
            assertFalse(ChangeParseAttempt.needsAnalysis("fictional", year, null, null))
        }
        assertTrue(failure.matches("fictional", 2032))
        assertFalse(failure.matches("fictional", 2033))
        assertFalse(ChangeParseAttempt.needsAnalysis("fictional", 2032, null, failure))
        assertTrue(ChangeParseAttempt.needsAnalysis("fictional", 2033, null, failure))
        val waiting = failure.copy(failure = ChangeParseError(ChangeParseError.Code.staleConfirmation))
        fun needs(digest: String, identity: String?) =
            ChangeParseAttempt.needsAnalysis(digest, 2032, null, waiting, personalSourceIdentity = identity)
        assertFalse(needs("fictional", "own"))
        assertTrue(needs("fictional", null))
        assertTrue(needs("other", "own"))
    }
}
