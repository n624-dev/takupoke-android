package jp.n624.takupoke.core.status

import java.time.Instant
import jp.n624.takupoke.core.events.SchoolEventsSourcePresentation
import jp.n624.takupoke.core.events.SchoolEventsSourceStatus.SourceLink
import jp.n624.takupoke.core.status.StatusPresentation.Tone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val PERIOD = "\"checkedAt\":\"2032-04-01T00:00:00.123Z\",\"validUntil\":\"2032-04-01T00:03:00.123Z\""
private const val REVIEWED = "\"reviewed\",\"reviewCheckedAt\":\"2032-03-31T23:55:00Z\""
private const val NOT_REVIEWED = "\"unknown\",\"reviewCheckedAt\":null"

private fun version(sourceState: String = "source_differs", review: String = NOT_REVIEWED) = """
    {"schoolYear":2032,"format":"v2","dataVersion":"sha256-${"a".repeat(64)}","sourceState":"$sourceState",
     "sourceCheckedAt":"2032-03-31T23:59:00Z","reviewState":$review}
"""

internal fun functionalStatus(period: String = PERIOD, events: String = "{$PERIOD,\"versions\":[${version()}]}") = """
    {"schemaVersion":1,"service":"takupoke-api","state":"ok",$period,
     "features":[{"id":"events","required":true,"state":"ok",$PERIOD,"lastSuccessfulAt":"2032-04-01T00:00:00.123Z"}],
     "data":{"events":$events}}
""".encodeToByteArray()

class EventPublisherStatusTest {
    private fun decode(bytes: ByteArray) = FunctionalStatusSnapshot.decode(bytes, MonitoredService.api)
    private fun withVersion(value: String) = decode(functionalStatus(events = "{$PERIOD,\"versions\":[$value]}"))

    private val snapshot = decode(functionalStatus())
    private val now = snapshot.checkedAt.plusSeconds(1)

    private fun presentation(
        message: String, lastSuccessAt: Instant? = null, waiting: Boolean = false, link: SourceLink? = null,
    ) = SchoolEventsSourcePresentation(
        message = message, warningMessage = message.takeIf { waiting }, lastSuccessfulMessage = null, lastSuccessAt = lastSuccessAt,
        receivedAt = null, updateWaiting = waiting, sourceLink = link,
        evidence = if (waiting) SchoolEventsSourcePresentation.Evidence.differs else SchoolEventsSourcePresentation.Evidence.unknown,
    )

    @Test
    fun functionalStatusSeparatesFreshFeaturesAndEventEvidence() {
        assertFailsWith<InvalidServiceStatusException> {
            FunctionalStatusSnapshot.decode(functionalStatus(), MonitoredService.authentication)
        }
        val feature = assertNotNull(snapshot.feature("events"))
        assertEquals(Tone.good, feature.presentation(now).tone)
        assertEquals(Tone.unknown, feature.presentation(snapshot.validUntil).tone)
        assertEquals(snapshot.checkedAt, feature.lastSuccessfulAt)
        assertEquals("source_differs", snapshot.eventVersion(2032, "v2", now)?.sourceState)
        assertNull(snapshot.eventVersion(2032, "v1", now))
        assertNull(snapshot.eventVersion(2031, "v2", now))
        assertNull(snapshot.eventVersion(2032, "v2", snapshot.validUntil))

        val shortened = "\"checkedAt\":\"2032-04-01T00:00:00.123Z\",\"validUntil\":\"2032-04-01T00:00:01Z\""
        val expired = decode(functionalStatus(period = shortened))
        assertEquals(Tone.unknown, expired.featurePresentation("events", now).tone)
        assertNotNull(expired.eventVersion(2032, "v2", now), "Event evidence has its own validity period")
    }

    @Test
    fun aDifferenceIsAwaitedUntilAReviewedMatch() {
        val waiting = EventPublisherStatus().accept(snapshot, now)
        val matchedOnly = waiting.accept(withVersion(version("matched")), now)
        assertTrue(matchedOnly.isWaiting(2032, "v2"))
        val updated = withVersion(version("matched", REVIEWED))
        val late = matchedOnly.accept(updated, snapshot.validUntil)
        assertTrue(late.isWaiting(2032, "v2"))
        val publisher = late.accept(updated, now)
        assertFalse(publisher.isWaiting(2032, "v2"))

        val observation = assertNotNull(publisher.observation(2032, "v2"))
        assertEquals("reviewed", observation.version.reviewState)
        assertEquals(snapshot.checkedAt, observation.observedAt)
        assertNull(publisher.observation(2032, "v1"))
        // The observation survives a relaunch; a damaged archive restores nothing.
        assertEquals(observation, EventPublisherStatus(publisher.archive).observation(2032, "v2"))
        assertNull(EventPublisherStatus("壊れた記録").observation(2032, "v2"))
        assertNull(EventPublisherStatus(null).observation(2032, "v2"))

        val withoutEdition = decode(
            functionalStatus(events = """{"checkedAt":"2032-04-01T00:00:01Z","validUntil":"2032-04-01T00:03:00Z","versions":[]}"""),
        )
        assertNull(withoutEdition.eventVersion(2032, "v2", now))
        assertEquals(observation, publisher.accept(withoutEdition, now).observation(2032, "v2"))

        val online = assertNotNull(updated.eventVersion(2032, "v2", now))
        val matchedAt = assertNotNull(online.sourceCheckedAt)
        assertFalse(publisher.isWaiting(2032, "v2", matchedAt.minusSeconds(1)))
        assertTrue(publisher.isWaiting(2032, "v2", matchedAt.plusSeconds(1)))
        val earlier = presentation("更新待ち", matchedAt.minusSeconds(1), waiting = true)
        val reconciled = assertNotNull(publisher.presentation(2032, "v2", online, earlier, now))
        assertFalse(reconciled.updateWaiting)
        assertNull(reconciled.warningMessage)
    }

    @Test
    fun anEndedComparisonIsNotAwaitedAndLinksComeFromTheServer() {
        val waiting = EventPublisherStatus().accept(snapshot, now)
        val ended = assertNotNull(waiting.presentation(2032, "v2", null, presentation("照合なし", link = SourceLink.Ended), now))
        assertTrue(ended.comparisonEnded)
        assertFalse(ended.updateWaiting)
        val address = SourceLink.Address("https://www.kagawa-nct.ac.jp/fictional/2032.pdf")
        val known = waiting.presentation(2032, "v2", null, presentation("一致", link = address), now)
        assertEquals("2032.pdf", known?.officialSourceURL?.substringAfterLast('/'))
        assertNull(assertNotNull(waiting.presentation(2032, "v2", null, null, now)).officialSourceURL)
    }

    @Test
    fun aSourceDifferenceIsPublisherUpdateWaitingEvenDuringARecheck() {
        val source = presentation("更新待ち。端末の再取得では解消しません。", now, waiting = true)
        val value = StatusPresentation.schoolEvents(
            ready = true, failed = false, checking = true, cacheFailed = false, acquired = true, source = source,
        )
        assertEquals("更新待ち", value.title)
        assertEquals(Tone.attention, value.tone)
        assertTrue(value.needsAttention)
    }
}
