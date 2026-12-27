package jp.n624.takupoke.core.events

import java.util.stream.IntStream
import jp.n624.takupoke.core.status.StatusPresentation
import jp.n624.takupoke.core.status.StatusPresentation.Tone
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Instant
import kotlin.io.path.createSymbolicLinkPointingTo
import kotlin.io.path.deleteExisting
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SchoolEventsSourceStatusTest {
    @TempDir
    lateinit var root: Path
    private val success = "2032-05-01T03:04:05.842Z"
    private val instant = Instant.parse(success)
    private val sourceHash = "a".repeat(64)
    private val version = "sha256-" + "b".repeat(64)

    private fun wire(
        status: String = "matched", success: String? = "matched", date: String? = this.success, checking: Boolean = false,
        stale: Boolean = false, year: Int = 2032, hash: String = sourceHash, version: String = this.version,
        next: String = "2032-05-02T03:04:05Z", link: JsonElement? = null,
    ): ByteArray = EventsJson.encode(
        buildJsonObject {
            put("version", "v1")
            put("schoolYear", year)
            put("dataVersion", version)
            put("adoptedSourcePdfSha256", hash)
            put("status", status)
            put("lastSuccessfulStatus", success)
            put("lastSuccessAt", date)
            put("lastAttemptAt", "2032-05-01T03:04:05Z")
            put("nextAttemptAt", next)
            put("checking", checking)
            put("stale", stale)
            link?.let { put("sourceUrl", it) }
        },
    )

    private fun response(data: ByteArray = wire(), year: Int = 2032) = SchoolEventsSourceStatus.decode(data, year)

    private fun cached(data: ByteArray = wire(), at: Instant = instant, year: Int = 2032) =
        SavedSchoolEventsSourceStatus(at, response(data, year))

    private fun saved(
        year: Int = 2032, hash: String = sourceHash, version: String = this.version, tag: String? = null,
    ) = SavedSchoolEvents(
        instant,
        SchoolEventsPayload(
            "v1", year, hash, tag, listOf(SchoolEventsPayload.Event("$year-04-01", "$year-04-01", "架空行事A", "行事")),
        ),
        "W/\"" + version.removePrefix("sha256-") + "\"",
    )

    private fun present(data: ByteArray, age: Long = 0, error: String? = null) =
        SchoolEventsSourcePresentation.make(saved(), cached(data), error, instant.plusSeconds(age))

    private fun rejects(block: () -> Unit) {
        assertFailsWith<SchoolEventsError.InvalidResponse> { block() }
    }

    @Test fun datesAcceptOffsetsAndFractionsOnly() {
        assertEquals(instant, SchoolEventsSourceStatus.date(success))
        assertEquals(Instant.parse("2032-05-01T03:04:05Z"), SchoolEventsSourceStatus.date("2032-05-01T12:04:05+09:00"))
        for (value in listOf(null, "", "invalid", "2032-05-01", "2032-02-30T00:00:00Z", "0".repeat(41))) {
            assertNull(SchoolEventsSourceStatus.date(value))
        }
    }

    @Test fun sourceStatusValidatesWireVersionYearHashesStatesAndFractionalDates() {
        val value = response()
        assertEquals(SchoolEventsSourceStatus.Status.matched, value.status)
        assertEquals(instant, SchoolEventsSourceStatus.date(value.lastSuccessAt))
        for (data in listOf(
            wire(status = "invented"), wire(year = 2033), wire(hash = "abc"), wire(version = "sha256-ABC"),
            wire(date = "not a date"), wire(success = null, date = null), wire(success = "unavailable"),
            wire(success = "source_differs"), ByteArray(16_385) { 32 },
        )) rejects { response(data) }
        assertEquals(
            SchoolEventsSourceStatus.Status.unknown, response(wire(status = "unknown", success = null, date = null)).status,
        )
        assertEquals(
            SchoolEventsSourceStatus.Status.matched, response(wire(status = "unavailable")).lastSuccessfulStatus,
        )
    }

    @Test fun onlyTheYearsOwnOfficialPDFIsLinked() {
        fun link(value: String?, year: Int = 2032): SchoolEventsSourcePresentation {
            val data = wire("source_differs", "source_differs", year = year, link = value?.let(::JsonPrimitive))
            val response = response(data, year)
            assertEquals(response, response(response.encoded(), year))
            return SchoolEventsSourcePresentation.make(
                saved(year), SavedSchoolEventsSourceStatus(instant, response), null, instant,
            )
        }
        val official = "https://www.kagawa-nct.ac.jp/fictional/2032.pdf"
        assertEquals(official, link(official).officialSourceURL)
        assertTrue(link(official).updateWaiting)
        for (refused in listOf(
            "http://www.kagawa-nct.ac.jp/a.pdf", "https://example.invalid/a.pdf",
            "https://kagawa-nct.ac.jp.example.invalid/a.pdf", "https://www.kagawa-nct.ac.jp@example.invalid/a.pdf",
            "https://user@www.kagawa-nct.ac.jp/a.pdf", "https://www.kagawa-nct.ac.jp:8443/a.pdf",
            "https://www.kagawa-nct.ac.jp\\@example.invalid/a.pdf", "javascript:alert(1)", "/a.pdf", "",
        )) {
            val value = link(refused)
            assertNull(value.officialSourceURL, refused)
            assertTrue(value.updateWaiting, "The comparison result stays usable: $refused")
        }
        // Without the field only the built-in year has a link; no year borrows another year's.
        assertNull(link(null).officialSourceURL)
        assertNotNull(link(null, 2026).officialSourceURL)
        rejects { response(wire(link = JsonPrimitive(1))) }
    }

    @Test fun endedComparisonStopsWaitingAndOffersNoLink() {
        val official = JsonPrimitive("https://www.kagawa-nct.ac.jp/a.pdf")
        val differs = cached(wire("source_differs", "source_differs", year = 2026, link = official), year = 2026)
        val ended = SavedSchoolEventsSourceStatus(
            instant.plusSeconds(60), response(wire("unknown", null, null, year = 2026, link = JsonNull), 2026), previous = differs,
        )
        assertNull(ended.previousSuccess)
        assertTrue(ended.isValid(2026))
        val later = instant.plusSeconds(72 * 3_600)
        val shown = SchoolEventsSourcePresentation.make(saved(2026), ended, null, later, firstFailureAt = instant)
        assertTrue(shown.comparisonEnded)
        assertFalse(shown.updateWaiting)
        assertFalse(shown.warning)
        assertNull(shown.officialSourceURL, "The built-in address may hold another year's PDF by now")
        assertEquals(SchoolEventsSourcePresentation.Evidence.unknown, shown.evidence)
        assertTrue("照合を行っていません" in shown.message)
        val newerEvents = saved(2026, version = "sha256-" + "d".repeat(64))
        val newer = SchoolEventsSourcePresentation.make(newerEvents, ended, null, later, firstFailureAt = instant)
        assertTrue(newer.comparisonEnded)
        assertNull(newer.officialSourceURL)
        assertNull(newer.warningMessage)
    }

    @Test fun metadataBindingRequiresYearAdoptedHashAndEventsVersionButNotPDFETag() {
        val status = response()
        assertTrue(status.matches(saved(tag = "\"changed-etag-only\"")))
        assertFalse(status.matches(saved(year = 2033)))
        assertFalse(status.matches(saved(hash = "c".repeat(64))))
        assertFalse(status.matches(saved(version = "sha256-" + "d".repeat(64))))
        for (etag in listOf("\"arbitrary-v1\"", null)) {
            val legacy = SavedSchoolEvents(instant, saved().payload, etag)
            assertNull(legacy.dataVersion)
            assertFalse(status.matches(legacy))
        }
    }

    @Test fun metadataLifetimeIsTwelveHoursOrSixtySecondsWhileCheckingAndRejectsClockRollback() {
        val value = cached()
        assertTrue(value.isFresh(instant.plusSeconds(43_199)))
        assertFalse(value.isFresh(instant.plusSeconds(43_200)))
        assertFalse(value.isFresh(instant.minusSeconds(1)))
        val checking = cached(wire(checking = true))
        assertTrue(checking.isFresh(instant.plusSeconds(59)))
        assertFalse(checking.isFresh(instant.plusSeconds(60)))
        val mismatched = SavedSchoolEventsSourceStatus(
            instant, response(wire(hash = "c".repeat(64))), requestedTarget = SchoolEventsSourceTarget(saved()),
        )
        assertFalse(mismatched.matches(saved()))
        assertTrue(value.matches(saved()))
        assertEquals(instant.plusSeconds(43_200), value.nextRegularCheck)
        val beforeDailyExpiry = cached(at = instant.plusSeconds(23 * 3_600))
        assertEquals(Instant.parse("2032-05-02T03:04:05Z"), beforeDailyExpiry.nextRegularCheck)
        val laterAttempt = cached(wire(next = "2032-05-02T04:04:05Z"), at = beforeDailyExpiry.receivedAt)
        assertEquals(instant.plusSeconds(86_400), laterAttempt.nextRegularCheck)
    }

    @Test fun presentationSeparatesMatchedDifferenceUnknownFailureStalenessAndSnapshotMismatch() {
        assertFalse(present(wire()).warning)
        val differs = present(wire("source_differs", "source_differs"))
        assertTrue(differs.warning)
        assertTrue(differs.updateWaiting)
        assertTrue("更新待ち" in differs.message)
        assertTrue("再取得しても解消しません" in differs.message)
        assertTrue("未確認" in present(wire("unknown", null, null)).message)
        val failed = present(wire("unavailable"))
        assertFalse(failed.warning)
        assertEquals(instant, failed.lastSuccessAt)
        assertTrue("一致" in assertNotNull(failed.lastSuccessfulMessage))
        assertTrue("古く" in present(wire(), age = 43_200).message)
        assertTrue("古く" in present(wire(stale = true)).message)
        assertTrue("架空の通信失敗" in present(wire(), error = "架空の通信失敗").message)
        assertTrue("配信版が一致しない" in present(wire(version = "sha256-" + "e".repeat(64))).message)
        assertNull(present(wire(hash = "e".repeat(64))).lastSuccessAt)
        assertFalse(SchoolEventsSourcePresentation.make(saved(), null, null, instant).warning)
    }

    @Test fun exhaustedFollowUpsShowUnconfirmedWhileKeepingLastSuccess() {
        val display = SchoolEventsSourcePresentation.make(
            saved(), cached(wire(checking = true)), "元PDFの確認結果をまだ取得できません。後で自動確認します。", instant,
            firstFailureAt = instant,
        )
        assertTrue("後で自動確認" in display.message)
        assertFalse(display.warning)
        assertEquals(instant, display.lastSuccessAt)
        assertTrue("一致" in assertNotNull(display.lastSuccessfulMessage))
        assertEquals("学校の元PDFと配信データの内容は一致しています。", present(wire()).message)
    }

    @Test fun structuredEvidenceNeverPromotesStaleFailedOrMismatchedResultsToMatched() {
        val evidence = SchoolEventsSourcePresentation.Evidence.entries.associateBy { it.name }
        fun expect(name: String, data: ByteArray, age: Long = 0, error: String? = null) =
            assertEquals(evidence[name], present(data, age, error).evidence)
        expect("matched", wire())
        expect("differs", wire("source_differs", "source_differs"))
        expect("checking", wire(checking = true))
        expect("unknown", wire(checking = true), age = 60)
        expect("unknown", wire(), age = 43_200)
        expect("unknown", wire(stale = true))
        expect("unknown", wire("unavailable"))
        expect("unknown", wire("unknown", null, null))
        expect("unknown", wire(), error = "架空の通信失敗")
        expect("unknown", wire(hash = "e".repeat(64)))
        assertEquals(evidence["unknown"], SchoolEventsSourcePresentation.make(saved(), null, null, instant).evidence)
    }

    @Test fun expiredCheckingDescribesThePastWithoutDiscardingSuccessfulEvidence() {
        val cached = cached(wire(checking = true))
        val restored = SavedSchoolEventsSourceStatus.fromJson(EventsJson.parse(EventsJson.encode(cached.toJson())))
        for (age in listOf(59L, 60, 61, 3_600, 43_200, 86_400)) {
            val at = instant.plusSeconds(age)
            val display = SchoolEventsSourcePresentation.make(saved(), restored, null, at)
            assertEquals(age < 60, restored.isFresh(at))
            assertEquals(age < 60, "APIが元PDFを確認中です" in display.message)
            assertEquals(age >= 60, "前回確認時" in display.message)
            assertFalse(display.warning)
            assertEquals(instant, display.lastSuccessAt)
            assertTrue("一致" in assertNotNull(display.lastSuccessfulMessage))
        }
        val later = instant.plusSeconds(61)
        val failed = SchoolEventsSourcePresentation.make(saved(), restored, "架空の通信失敗", later)
        assertEquals("架空の通信失敗", failed.message)
        assertEquals(instant, failed.lastSuccessAt)
        val mismatched = SchoolEventsSourcePresentation.make(saved(hash = "c".repeat(64)), restored, null, later)
        assertTrue("一致しない" in mismatched.message)
        assertNull(mismatched.lastSuccessAt)
    }

    @Test fun advisoryStorePreservesNewestSuccessAcrossUnavailableOlderEdgeAndReload() {
        val store = SchoolEventsStore(root)
        val first = cached(wire("source_differs", "source_differs"))
        val unavailable = SavedSchoolEventsSourceStatus(
            instant.plusSeconds(1), response(wire("unavailable", null, null)), previous = first,
        )
        store.saveSourceStatus(unavailable)
        val restored = assertNotNull(store.loadSourceStatus(2032))
        assertEquals(unavailable, restored)
        val display = SchoolEventsSourcePresentation.make(saved(), restored, null, instant)
        assertEquals(instant, display.lastSuccessAt)
        assertTrue("差異" in assertNotNull(display.lastSuccessfulMessage))
        assertTrue("確認できませんでした" in display.message)
        val old = SavedSchoolEventsSourceStatus(instant, response(wire(date = "2032-04-30T03:04:05Z")), previous = restored)
        assertEquals(SchoolEventsSourceStatus.Status.sourceDiffers, old.successfulResponse?.status)
        val changed = SavedSchoolEventsSourceStatus(instant, response(wire(hash = "c".repeat(64))), previous = old)
        assertNull(changed.previousSuccess)
    }

    @Test fun damagedOversizedSymlinkAndWrongYearMetadataCannotBlockHealthyEvents() {
        val store = SchoolEventsStore(root)
        store.save(saved().payload, apiETag = saved().apiETag)
        val events = root.resolve("events-2032.json")
        val original = events.readBytes()
        val file = root.resolve("source-status-2032.json")
        for (bytes in listOf(
            "{broken".encodeToByteArray(), ByteArray(18_433) { 32 },
            EventsJson.encode(cached(wire(year = 2033), year = 2033).toJson()),
        )) {
            file.writeBytes(bytes)
            rejects { store.loadSourceStatus(2032) }
            assertEquals(saved().payload, store.loadAvailable().saved[2032]?.payload)
            assertTrue(store.loadAvailable().failedYears.isEmpty())
        }
        file.deleteExisting()
        file.createSymbolicLinkPointingTo(events)
        rejects { store.loadSourceStatus(2032) }
        store.saveSourceStatus(cached())
        assertNotNull(store.loadSourceStatus(2032))
        assertContentEquals(original, events.readBytes())
    }

    @Test fun longWarningUsesSuccessfulObservationOrPersistedFirstFailure() {
        val matched = cached(at = instant.plusSeconds(47 * 3_600))
        for (age in listOf(172_799L, 172_800, 172_801)) {
            for (cached in listOf(null, matched)) {
                val value = SchoolEventsSourcePresentation.make(
                    saved(), cached, null, instant.plusSeconds(age),
                    firstFailureAt = if (cached == null) instant else instant.plusSeconds(86_400), checking = true,
                )
                assertEquals(age >= 172_800, value.warning)
            }
        }
    }

    @Test fun persistedRetryBackoffIsIndependentOfConfirmationAndClockRollback() {
        val store = SchoolEventsStore(root)
        store.save(saved())
        var state = SchoolEventsRefreshState(SchoolEventsSourceTarget(saved()), SchoolEventsFormat.v2)
        var date = instant
        for (interval in listOf(900L, 1_800, 3_600, 3_600)) {
            state = state.copy(source = state.source.failed(date))
            assertEquals(date.plusSeconds(interval), state.source.retryAt)
            assertEquals(instant, state.source.firstFailureAt)
            assertNull(state.body.retryAt)
            date = date.plusSeconds(interval)
        }
        store.saveRefreshState(state)
        assertEquals(state, store.loadRefreshState(2032))
        val rolledBack = instant.minusSeconds(900)
        assertEquals(rolledBack.plusSeconds(3_600), state.adjustedClock(rolledBack).source.retryAt)
        root.resolve("refresh-2032.json").writeText("{broken")
        rejects { store.loadRefreshState(2032) }
        val restored = store.loadAvailable().saved[2032]
        assertEquals(saved().payload, restored?.payload)
        assertNull(restored?.lastEventsCheckedAt)
    }

    @Test fun statusDoesNotHideAnEventsFailureOrCheckBehindACachedPDFMatch() {
        val source = present(wire())
        assertEquals(SchoolEventsSourcePresentation.Evidence.matched, source.evidence)
        fun status(
            ready: Boolean = true, failed: Boolean = false, checking: Boolean = false, cacheFailed: Boolean = false,
            acquired: Boolean = true,
        ) = StatusPresentation.schoolEvents(ready, failed, checking, cacheFailed, acquired, source).tone
        assertEquals(Tone.good, status())
        assertEquals(Tone.attention, status(failed = true))
        assertEquals(Tone.checking, status(checking = true))
        assertEquals(Tone.unavailable, status(ready = false, failed = true))
        assertEquals(Tone.attention, status(cacheFailed = true))
        assertEquals(Tone.neutral, status(acquired = false))
        assertEquals(SchoolEventsSourcePresentation.Evidence.matched, source.evidence)
    }

    @Test fun concurrentDatesKeepOffsetsAndFractionsIndependent() {
        val inputs = listOf(null, "", success, "2032-05-01T12:04:05+09:00", "2032-05-01T03:04:05Z", "invalid", "0".repeat(41))
        val whole = Instant.parse("2032-05-01T03:04:05Z")
        val expected = listOf(null, null, instant, whole, whole, null, null)
        IntStream.range(0, 256).parallel().forEach {
            val index = it % inputs.size
            assertEquals(expected[index], SchoolEventsSourceStatus.date(inputs[index]))
        }
    }
}
