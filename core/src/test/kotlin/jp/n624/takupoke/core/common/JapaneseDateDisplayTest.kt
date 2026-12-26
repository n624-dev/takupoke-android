package jp.n624.takupoke.core.common

import java.time.Instant
import java.time.LocalDate
import java.util.Locale
import java.util.TimeZone
import jp.n624.takupoke.core.l10n.AppLanguage
import jp.n624.takupoke.core.l10n.L10n
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

class JapaneseDateDisplayTest {
    private val display = JapaneseDateDisplay
    private val ja = display.locale("ja", "JP")
    private val us = display.locale("en", "US")
    private val gb = display.locale("en", "GB")
    private val zone = TimeZone.getDefault()
    private val language = L10n.language

    @BeforeTest fun foreignDevice() {
        TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
        L10n.language = AppLanguage.JAPANESE
    }

    @AfterTest fun restore() {
        TimeZone.setDefault(zone)
        L10n.language = language
    }

    private fun date(value: String): LocalDate = requireNotNull(SchoolDate(iso8601 = value))

    @Test fun timestampsUseTheDateInJapan() {
        val instant = Instant.parse("2026-10-01T15:30:00Z")
        assertEquals("2026年10月2日 00:30", display.dateTime(instant, locale = ja))
        assertEquals("2026年10月2日 00:30:05", display.dateTime(instant.plusSeconds(5), seconds = true, locale = ja))
        assertEquals("Oct 2, 2026 at 00:30", display.dateTime(instant, locale = us))
        assertEquals("00:30", display.time(instant, locale = ja))
        assertEquals("2027年4月1日 00:05", display.dateTime(Instant.parse("2027-03-31T15:05:00Z"), locale = ja))
    }

    @Test fun commonFormatsFollowTheAgreedTable() {
        val day = date("2026-12-01")
        assertEquals("2026年12月1日", display.full(day, ja))
        assertEquals("2026年12月1日（火）", display.fullWithWeekday(day, ja))
        assertEquals("12月1日", display.monthDay(day, ja))
        assertEquals("12月1日（火）", display.monthDayWithWeekday(day, ja))
        assertEquals("12/1（火）", display.numericWithWeekday(day, ja))
        assertEquals("08:50〜09:35", display.timeRange("8:50", "09:35", ja))
        assertEquals("08:50〜未定", display.timeRange("08:50", "未定", ja))
        assertEquals("2026年12月1日〜4日", display.period(day, date("2026-12-04"), ja))
        assertEquals("2026年11月30日〜12月4日", display.period(date("2026-11-30"), date("2026-12-04"), ja))
        assertEquals("2026年12月28日〜2027年1月5日", display.period(date("2026-12-28"), date("2027-01-05"), ja))
        assertEquals("2026年12月1日", display.period(day, day, ja))
        assertEquals("2026年12月1日〜4日", display.period("2026-12-01", "2026-12-04", ja))
        assertEquals("2026年12月1日", display.period("2026-12-01", "2026-12-01", ja))
        assertEquals("2026年12月1日〜未定", display.period("2026-12-01", "未定", ja))
        assertEquals("12月1日〜4日", display.nearPeriod("2026-12-01", "2026-12-04", day, ja))
        assertEquals("12月26日〜1月4日", display.nearPeriod("2026-12-26", "2027-01-04", day, ja))
        assertEquals("2028年12月1日〜4日", display.nearPeriod("2028-12-01", "2028-12-04", day, ja))
        assertEquals("2026年度", display.schoolYear(2026))
    }

    @Test fun savedTimestampsAreShownInTheCommonFormat() {
        assertEquals("2026年12月1日 21:34", display.savedTimestamp("2026/12/01 21:34", ja))
        assertEquals("2026年12月1日 08:05:09", display.savedTimestamp("2026/12/01 08:05:09", ja))
        assertEquals("2026年12月1日", display.savedTimestamp("2026/12/01", ja))
        assertEquals("架空の更新日時", display.savedTimestamp("架空の更新日時", ja))
        assertEquals("2026/12/01 25:00", display.savedTimestamp("2026/12/01 25:00", ja))
        assertEquals("Dec 1, 2026 at 21:34", display.savedTimestamp("2026/12/01 21:34", us))
    }

    @Test fun englishFollowsTheRegionWithTwentyFourHours() {
        val day = date("2026-12-01")
        val evening = requireNotNull(day.dateInJapan(21, 34))
        assertEquals("Dec 1, 2026", display.full(day, us))
        assertEquals("Tue, Dec 1, 2026", display.fullWithWeekday(day, us))
        assertEquals("Dec 1, 2026 at 21:34", display.dateTime(evening, locale = us))
        assertEquals("1 Dec 2026 at 21:34", display.dateTime(evening, locale = gb))
        assertEquals("08:50–09:35", display.timeRange("08:50", "09:35", us))
        assertEquals("Dec 1, 2026 – Dec 4, 2026", display.period(day, date("2026-12-04"), us))
        assertEquals("Tue 12/1", display.numericWithWeekday(day, us))
        assertEquals("1 Dec", display.monthDay(day, gb))
        assertEquals("Tuesday", display.fullWeekday(day, us))
    }

    @Test fun unsupportedLanguagesFallBackToJapaneseAndUnknownTextIsKept() {
        val fallback: Locale = display.locale("fr", "US")
        val day = date("2027-04-01")
        assertEquals("4月1日（木）", display.monthDayWithWeekday(day, fallback))
        assertEquals("木曜日", display.fullWeekday(day, fallback))
        assertEquals("2027-02-29", display.full("2027-02-29", us))
        assertEquals("架空の期間未確認", display.full("架空の期間未確認", us))
        assertEquals("31 Mar 2027", display.full("2027-03-31", gb))
    }

    @Test fun weekRangeUsesBothMonths() {
        val start = date("2027-03-29")
        val end = start.addingDays(6)
        assertEquals("3/29〜4/4", display.weekRange(start, end, true, ja))
        assertEquals("Mar 29–Apr 4", display.weekRange(start, end, false, us))
        assertEquals("3/29–4/4", display.weekRange(start, end, true, us))
        assertEquals("4/5〜11", display.weekRange(date("2027-04-05"), date("2027-04-11"), true, ja))
    }

    @Test fun durationsLeaveOutZeroUnits() {
        listOf(
            Triple(0.0, "0秒", "0s"), Triple(30.0, "30秒", "30s"), Triple(60.0, "1分", "1m"), Triple(65.0, "1分5秒", "1m 5s"),
            Triple(2_009.0, "33分29秒", "33m 29s"), Triple(3_600.0, "1時間", "1h"), Triple(4_307.0, "1時間11分47秒", "1h 11m 47s"),
            Triple(86_400.0, "1日", "1d"), Triple(90_000.0, "1日1時間", "1d 1h"), Triple(-5.0, "0秒", "0s"), Triple(29.6, "30秒", "30s"),
        ).forEach { (seconds, japanese, english) ->
            assertEquals(japanese, display.duration(seconds, ja))
            assertEquals(english, display.duration(seconds, us))
        }
    }

    @Test fun clocksAndFullWeekdaysAreIndependentOfDeviceTime() {
        for (locale in listOf(ja, us, gb)) {
            assertEquals("00:05", display.clock(0, 5, locale))
            assertEquals("12:05", display.clock(12, 5, locale))
            assertEquals("20:05", display.clock(20, 5, locale))
        }
        val friday = date("2032-04-02")
        assertEquals("2032年4月2日（金）", display.fullWithWeekday(friday, ja))
        assertEquals("Fri, Apr 2, 2032", display.fullWithWeekday(friday, us))
    }

    @Test fun parsedSchoolDatesUseTheAppRegionAcrossApril() {
        val fallback = display.locale("fr", "US")
        val day = date("2027-04-01")
        assertEquals("4月1日", display.monthDay(day, fallback))
        assertEquals("2027年4月1日", display.full(day, fallback))
        assertEquals("木", display.weekday(day, fallback))
        assertEquals("Apr 1", display.monthDay(day, us))
        assertEquals("Apr 1, 2027", display.full(day, us))
        assertEquals("Thu", display.weekday(day, us))
        assertEquals("Thu, Apr 1", display.monthDayWithWeekday(day, us))
        assertEquals("Thursday", display.fullWeekday(day, us))
        assertEquals("1 Apr", display.monthDay(day, gb))
        assertEquals("Thu 1 Apr", display.monthDayWithWeekday(day, gb).replace("Thu,", "Thu"))
        assertEquals("2027年3月31日", display.full("2027-03-31", ja))
        assertEquals("2027年4月1日", display.full(day.iso8601, ja))
        assertEquals("Mar 31, 2027", display.full("2027-03-31", us))
        assertEquals("Apr 1, 2027", display.full(day.iso8601, us))
        val end = date("2027-04-04")
        assertEquals(2026, end.monday.schoolYear)
        assertEquals(2027, end.schoolYear)
        assertEquals("3/29〜4/4", display.weekRange(end.monday, end, true, fallback))
    }

    @Test fun comingEventsIncludeTheYearOnlyWhenNeeded() {
        val today = date("2026-12-22")
        assertEquals("12月25日", display.nearPeriod("2026-12-25", "2026-12-25", today, ja))
        assertEquals("12月26日〜1月4日", display.nearPeriod("2026-12-26", "2027-01-04", today, ja))
        assertEquals("2月1日〜4日", display.nearPeriod("2027-02-01", "2027-02-04", today, ja))
        assertEquals("Dec 26 – Jan 4", display.nearPeriod("2026-12-26", "2027-01-04", today, us))
        assertEquals("2027年12月25日", display.nearPeriod("2027-12-25", "2027-12-25", today, ja))
        assertEquals("12/22（火）", display.numericWithWeekday(today, ja))
        assertEquals("Tue 12/22", display.numericWithWeekday(today, us))
    }

    @Test fun foreignZoneAtTheSchoolYearBoundaryAndJapaneseMorningAndEvening() {
        TimeZone.setDefault(TimeZone.getTimeZone("Pacific/Honolulu"))
        val instant = Instant.parse("2027-03-31T15:05:00Z")
        assertEquals("2027年4月1日 00:05", display.dateTime(instant, locale = ja))
        assertEquals("2027年4月1日 00:05:00", display.dateTime(instant, seconds = true, locale = ja))
        val day = date("2026-12-01")
        val evening = requireNotNull(day.dateInJapan(21, 34)).plusSeconds(5)
        assertEquals("2026年12月1日 21:34", display.dateTime(evening, locale = ja))
        assertEquals("2026年12月1日 21:34:05", display.dateTime(evening, seconds = true, locale = ja))
        assertEquals("08:50", display.time(requireNotNull(day.dateInJapan(8, 50)), locale = ja))
        assertEquals("Dec 1, 2026 – Dec 4, 2026", display.period("2026-12-01", "2026-12-04", us))
    }
}
