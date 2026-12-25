package jp.n624.takupoke.core.events

import jp.n624.takupoke.core.status.StatusPresentation.Tone
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SchoolEventsWarningsTest {
    private val at = Instant.parse("2032-05-01T03:04:05Z")

    @Test fun selectedYearAcceptsOnlyFourDigitYearsInRange() {
        assertEquals(2032, selectedEventsYear("", 2032))
        assertEquals(2032, selectedEventsYear("  ", 2032))
        assertEquals(2031, selectedEventsYear(" 2031 ", 2032))
        for (text in listOf("1899", "9999", "203", "20312", "+203", "２０３１", "abcd")) {
            assertNull(selectedEventsYear(text, 2032), text)
        }
    }

    @Test fun checkResultKeepsTheAnswerAndAddsAnUnfinishedComparison() {
        val saved = SavedSchoolEvents(
            at,
            SchoolEventsPayload(
                "v1", 2032, "a".repeat(64), null,
                listOf(SchoolEventsPayload.Event("2032-04-01", "2032-04-01", "架空行事A", "行事")),
            ),
            null,
        )
        assertEquals(Tone.good, eventsCheckResult("確認しました。", null).tone)
        assertEquals("確認しました。", eventsCheckResult("確認しました。", null).title)
        val checking = SchoolEventsSourcePresentation.make(saved, null, null, at, checking = true)
        val result = eventsCheckResult("確認しました。", checking)
        assertEquals(SchoolEventsSourcePresentation.Evidence.checking, checking.evidence)
        assertTrue(result.title.startsWith("確認しました。") && result.title.length > "確認しました。".length)
        assertEquals(Tone.good, result.tone)
    }
}
