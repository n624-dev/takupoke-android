package jp.n624.takupoke.core.events

import jp.n624.takupoke.core.countdown.CountdownAnnouncementCoverage
import jp.n624.takupoke.core.countdown.CountdownAvailability
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SchoolEventsCountdownTest {
    @TempDir
    lateinit var root: Path

    @Test fun differencePersistsAndMismatchRecoveryOnlyChecksOneBody() = runTest {
        val f = SchoolEventsFixture(this, root)
        f.network.sourceDifference = true
        f.check(2032)
        assertEquals(1, f.network.bodies(2032))
        assertEquals(CountdownAvailability.sourceDifference, f.model.countdownSourceState(2032, f.now))
        assertTrue(f.presentation().warning)
        f.network.statusHTTP = 503
        f.check(2032, force = true)
        f.model = f.loaded()
        assertEquals(CountdownAvailability.sourceDifference, f.model.countdownSourceState(2032, f.now))
        assertTrue(f.presentation().warning)

        f.advanceTime(60)
        f.network.updated = true
        f.network.statusHTTP = 200
        f.network.sourceDifference = false
        f.network.successAt = "2032-05-01T03:05:05Z"
        f.check(2032, force = true)
        assertEquals("架空更新行事", f.title(2032))
        assertEquals(CountdownAvailability.available, f.model.countdownSourceState(2032, f.now))
        assertFalse(f.presentation().warning)
        assertEquals(2, f.network.bodies(2032))
        assertEquals(3, f.network.statuses(2032))
    }

    @Test fun confirmationEndsOneDayAfterTheSchoolPDFWasCompared() = runTest {
        val f = SchoolEventsFixture(this, root)
        f.network.successAt = "2032-05-01T03:04:05Z"
        assertEquals(true, f.check(2032, force = true))
        val limit = Instant.parse("2032-05-02T03:04:05Z")
        val before = f.model.countdownSourceEvidence(2032, limit.minusSeconds(1))
        assertEquals(CountdownAvailability.available, before.availability)
        assertEquals(limit, before.freshUntil)
        assertEquals(CountdownAvailability.sourcePending, f.model.countdownSourceState(2032, limit))
    }

    @Test fun activeSourceCheckIsDistinguishedFromUnknownAndFailure() = runTest {
        val f = SchoolEventsFixture(this, root)
        assertEquals(CountdownAvailability.sourcePending, f.model.countdownSourceState(2032, f.now))
        assertEquals(CountdownAnnouncementCoverage.missing, f.model.countdownAnnouncementCoverage(2032))
        f.network.holdStatus = true
        f.network.statusHTTP = 503
        assertNotNull(f.model.checkSource(2032))
        f.settle()
        assertEquals(CountdownAvailability.sourceChecking, f.model.countdownSourceState(2032, f.now))
        f.network.holdStatus = false
        f.network.release()
        f.settle()
        assertEquals(CountdownAvailability.sourceCheckFailed, f.model.countdownSourceState(2032, f.now))
        f.model = f.loaded()
        assertEquals(CountdownAvailability.sourcePending, f.model.countdownSourceState(2032, f.now))
        f.network.bodyHTTP = 503
        f.fetch(2032)
        assertEquals(CountdownAnnouncementCoverage.unavailable, f.model.countdownAnnouncementCoverage(2032))
    }
}
