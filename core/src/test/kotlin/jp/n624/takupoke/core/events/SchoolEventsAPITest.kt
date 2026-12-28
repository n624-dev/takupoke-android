package jp.n624.takupoke.core.events

import jp.n624.takupoke.core.common.SchoolDate
import jp.n624.takupoke.core.pdf.PDFEventClassification.EventType
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.LocalDate
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.path.createDirectory
import kotlin.io.path.createSymbolicLinkPointingTo
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.readBytes
import kotlin.io.path.readText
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

class SchoolEventsAPITest {
    @TempDir
    lateinit var temporary: Path
    private val root: Path get() = temporary.resolve("events")
    private val hash = "a".repeat(64)

    private fun day(iso8601: String): LocalDate = assertNotNull(SchoolDate(iso8601))

    private fun event(
        start: String = "2032-04-01", end: String = start, title: String = "架空行事A", tag: String = "行事",
    ) = SchoolEventsPayload.Event(start, end, title, tag)

    private fun payload(events: List<SchoolEventsPayload.Event>) =
        SchoolEventsPayload("v1", 2032, hash, "\"fictional-etag\"", events)

    private fun fictionalPayload(year: Int, title: String = "架空行事A") =
        SchoolEventsPayload("v1", year, hash, null, listOf(event("$year-04-01", title = title)))

    private fun rejects(block: () -> Unit) {
        assertFailsWith<SchoolEventsError.InvalidResponse> { block() }
    }

    @Test fun snapshotKeepsValidYearsAndReadFailures() {
        val folder = temporary.resolve(SchoolEventsStore.directoryName)
        SchoolEventsStore(folder).save(fictionalPayload(2032))
        val damaged = folder.resolve("events-2033.json")
        damaged.writeText("invalid")
        val snapshot = SchoolEventsStore.read(temporary, SchoolEventsFormat.v2)
        assertEquals(setOf(2032), snapshot.available.saved.keys)
        assertEquals(setOf(2033), snapshot.available.failedYears)
        assertEquals(SchoolEventsFormat.v2, snapshot.states[2032]?.requestedBodyFormat)
        assertEquals("invalid", damaged.readText())
    }

    @Test fun nearLimitPayloadRemainsReadableAfterSavingItsMetadataEnvelope() {
        val base = "架空" + "あ".repeat(140)
        val events = MutableList(1800) { event(title = base) }
        var remaining = 999_990 - payload(events).encoded().size
        assertTrue(remaining > 0)
        for (index in events.indices) {
            val extra = minOf(200 - events[index].title.length, remaining)
            events[index] = events[index].copy(title = events[index].title + "X".repeat(extra))
            remaining -= extra
        }
        assertEquals(0, remaining)
        val accepted = payload(events)
        assertEquals(999_990, accepted.encoded().size)
        SchoolEventsPayload.decode(accepted.encoded(), 2032)
        val store = SchoolEventsStore(root)
        store.save(accepted, apiETag = "\"" + "e".repeat(254) + "\"", fetchedAt = Instant.ofEpochSecond(1))
        val reopened = SchoolEventsStore(root).loadAvailable()
        assertTrue(reopened.failedYears.isEmpty())
        assertTrue(reopened.saved[2032]?.payload == accepted)
        val persisted = root.resolve("events-2032.json").readBytes()
        rejects { store.save(payload(events + event("2032-04-02", title = "架空の上限超過対照"))) }
        assertContentEquals(persisted, root.resolve("events-2032.json").readBytes())
    }

    @Test fun annualCoverageUsesValidatedYearEvenWithoutEventsOnDisplayedDay() {
        val store = SchoolEventsStore(root)
        store.save(fictionalPayload(2031))
        val day = day("2032-04-05")
        var coverage = SchoolEventsCoverage(store.loadAvailable().saved.keys)
        assertFalse(coverage.contains(day))
        assertTrue(coverage.contains(day("2032-03-31")))

        store.save(fictionalPayload(2032))
        val loaded = store.loadAvailable()
        assertTrue(assertNotNull(loaded.saved[2032]).payload.projectedEvents.none { it.date == "2032-04-05" })
        coverage = SchoolEventsCoverage(loaded.saved.keys)
        assertTrue(coverage.contains(day))
        root.resolve("events-2033.json").writeText("{fictional damaged JSON")
        val damaged = store.loadAvailable()
        assertEquals(setOf(2033), damaged.failedYears)
        assertFalse(SchoolEventsCoverage(damaged.saved.keys).contains(day("2033-04-01")))
    }

    @Test fun weekCoverageChecksEveryDayAcrossSchoolYearBoundary() {
        val start = day("2032-03-29")
        assertFalse(SchoolEventsCoverage(emptySet()).coversWeek(start))
        assertFalse(SchoolEventsCoverage(setOf(2031)).coversWeek(start))
        assertFalse(SchoolEventsCoverage(setOf(2032)).coversWeek(start))
        assertTrue(SchoolEventsCoverage(setOf(2031, 2032)).coversWeek(start))
        assertTrue(SchoolEventsCoverage(setOf(2032)).coversWeek(day("2032-04-05")))
        // The final weekend day counts too, even when only weekdays have columns.
        assertFalse(SchoolEventsCoverage(setOf(2034)).coversWeek(day("2035-03-26")))
    }

    @Test fun corruptYearRetainsHealthyYearsAndOriginalUntilVerifiedSameYearRepair() {
        val store = SchoolEventsStore(root)
        store.save(fictionalPayload(2032))
        val healthyFile = root.resolve("events-2032.json")
        val healthyBytes = healthyFile.readBytes()
        val damagedFile = root.resolve("events-2033.json")
        val damagedText = "{fictional damaged JSON"
        damagedFile.writeText(damagedText)
        val available = store.loadAvailable()
        assertEquals(setOf(2032), available.saved.keys)
        assertEquals(setOf(2033), available.failedYears)
        assertEquals(
            "2033年度の保存済み学校行事を読み取れません。正常な年度の結果は表示しています。該当年度を再取得してください。" +
                "端末内の結果は削除していません。",
            available.warning,
        )
        rejects { store.loadAll() }
        assertEquals(damagedText, damagedFile.readText())

        // A valid refresh of another year cannot acknowledge the damaged year.
        store.save(fictionalPayload(2034))
        assertEquals(setOf(2033), store.loadAvailable().failedYears)
        rejects { store.save(SchoolEventsPayload("invalid", 2033, hash, null, fictionalPayload(2033).events)) }
        assertEquals(damagedText, damagedFile.readText())

        val repaired = fictionalPayload(2033, "架空再取得行事A")
        store.save(repaired, fetchedAt = Instant.ofEpochSecond(2))
        val reloaded = SchoolEventsStore(root).loadAvailable()
        assertEquals(setOf(2032, 2033, 2034), reloaded.saved.keys)
        assertEquals(repaired, reloaded.saved[2033]?.payload)
        assertTrue(reloaded.failedYears.isEmpty())
        assertNull(reloaded.warning)
        assertContentEquals(healthyBytes, healthyFile.readBytes())
    }

    @Test fun oversizedNonregularAndWrongYearCachesAreReportedIndividually() {
        val store = SchoolEventsStore(root)
        store.save(fictionalPayload(2032))
        val oversized = root.resolve("events-2033.json")
        oversized.writeBytes(ByteArray(1_002_049) { 32 })
        val nonregular = root.resolve("events-2034.json").createDirectory()
        val wrongYear = root.resolve("events-2035.json")
        wrongYear.writeBytes(EventsJson.encode(SavedSchoolEvents(Instant.ofEpochSecond(1), fictionalPayload(2036), null).toJson()))
        val available = store.loadAvailable()
        assertEquals(setOf(2032), available.saved.keys)
        assertEquals(setOf(2033, 2034, 2035), available.failedYears)
        assertTrue(assertNotNull(available.warning).startsWith("2033、2034、2035年度"))
        assertEquals(1_002_049, oversized.readBytes().size)
        assertTrue(nonregular.isDirectory())
        assertFailsWith<Exception> { store.save(fictionalPayload(2034)) }
        assertTrue(nonregular.isDirectory())
        assertEquals(setOf(2033, 2034, 2035), store.loadAvailable().failedYears)
    }

    @Test fun symlinkCacheIsNotFollowedAndAtomicRepairRetainsHealthyTarget() {
        val store = SchoolEventsStore(root)
        store.save(fictionalPayload(2032))
        val healthy = root.resolve("events-2032.json")
        val bytes = healthy.readBytes()
        root.resolve("events-2033.json").createSymbolicLinkPointingTo(healthy)
        assertEquals(setOf(2033), store.loadAvailable().failedYears)
        store.save(fictionalPayload(2033))
        assertContentEquals(bytes, healthy.readBytes())
        assertTrue(store.loadAvailable().failedYears.isEmpty())
    }

    @Test fun directoryFailureDoesNotBecomeAvailableEmptyCache() {
        val store = SchoolEventsStore(root)
        root.deleteExisting()
        root.writeText("fictional non-directory root")
        assertFailsWith<java.io.IOException> { store.loadAvailable() }
    }

    @Test fun cancelledLoadCannotBecomeAvailableCache() {
        val store = SchoolEventsStore(root) { throw CancellationException() }
        assertFailsWith<CancellationException> { store.loadAvailable() }
    }

    @Test fun failedWriteLeavesNoTemporaryFile() {
        var cancelled = false
        val store = SchoolEventsStore(root) { if (cancelled) throw CancellationException() }
        store.save(fictionalPayload(2032))
        cancelled = true
        assertFailsWith<CancellationException> { store.save(fictionalPayload(2032, "架空更新行事")) }
        assertEquals(listOf("events-2032.json"), Files.newDirectoryStream(root).use { files -> files.map { it.fileName.toString() } })
        assertFalse(root.resolve("events-2032.json").readText().contains("架空更新行事"))
    }

    @Test fun validatesYearAndInclusiveDatesBeforeSaving() {
        val wholeYear = event("2032-04-01", "2033-03-31", "架空休業A", "授業なし")
        val data = payload(listOf(wholeYear)).encoded()
        val decoded = SchoolEventsPayload.decode(data, 2032)
        assertEquals(listOf(wholeYear), decoded.events)
        assertEquals("\"fictional-etag\"", decoded.sourcePdfETag)
        rejects { SchoolEventsPayload.decode(data, 2033) }
        for (invalid in listOf(
            event("2032-02-30", "2032-04-01"), event("2032-04-02", "2032-04-01"), event("2032-04-01", "2033-04-01"),
            event(tag = "未確認"), event(title = " "), event(title = "あ".repeat(201)),
        )) rejects { SchoolEventsPayload.decode(payload(listOf(invalid)).encoded(), 2032) }
        rejects { SchoolEventsPayload.decode(payload(emptyList()).encoded(), 2032) }
        // The limit counts what a reader sees as one character.
        SchoolEventsPayload.decode(payload(listOf(event(title = "か\u3099".repeat(200)))).encoded(), 2032)
    }

    @Test fun jsonTypesAreExact() {
        val valid = fictionalPayload(2032).encoded().decodeToString()
        SchoolEventsPayload.decode(valid.encodeToByteArray(), 2032)
        for ((from, to) in listOf(
            "\"schoolYear\":2032" to "\"schoolYear\":\"2032\"",
            "\"title\":\"架空行事A\"" to "\"title\":1",
            "\"title\":\"架空行事A\"" to "\"title\":null",
            "\"events\":[" to "\"other\":[",
        )) {
            assertTrue(from in valid)
            rejects { SchoolEventsPayload.decode(valid.replace(from, to).encodeToByteArray(), 2032) }
        }
        rejects { SchoolEventsPayload.decode(valid.encodeToByteArray() + byteArrayOf(0xff.toByte()), 2032) }
        SchoolEventsPayload.decode(valid.replace("{\"version\"", "{\"future\":{},\"version\"").encodeToByteArray(), 2032)
    }

    @Test fun legacyPayloadWithoutETagLoadsButMalformedValidatorIsRejected() {
        val legacy = SchoolEventsPayload("v1", 2032, hash, null, listOf(event()))
        assertNull(SchoolEventsPayload.decode(legacy.encoded(), 2032).sourcePdfETag)
        val invalid = SchoolEventsPayload("v1", 2032, hash, "W/\"fictional\"", listOf(event()))
        rejects { SchoolEventsPayload.decode(invalid.encoded(), 2032) }
    }

    @Test fun savedResultsSurviveInvalidReplacement() {
        val store = SchoolEventsStore(root)
        val tag = "W/\"fictional-response-v1\""
        store.save(payload(listOf(event())), apiETag = tag, fetchedAt = Instant.ofEpochSecond(1))
        rejects { store.save(SchoolEventsPayload("v2", 2032, hash, null, listOf(event()))) }
        val restored = assertNotNull(store.loadAll()[2032])
        assertEquals(listOf(event()), restored.payload.events)
        assertEquals(Instant.ofEpochSecond(1), restored.fetchedAt)
        assertEquals(tag, restored.apiETag)
    }

    @Test fun acceptedEventResponseWithUnescapedSlashesSurvivesReload() {
        val entries = List(2_000) { index ->
            SchoolEventsPayload.IdentifiedEvent(
                "fictional-$index", "架空行事 " + "あ".repeat(92) + "/".repeat(90), "行事",
                listOf(SchoolEventsPayload.Range("2032-04-01", "2032-04-01")),
            )
        }
        val original = SchoolEventsPayload(2032, hash, null, entries)
        val accepted = SchoolEventsPayload.decode(original.encoded(), 2032, SchoolEventsFormat.v2)
        assertTrue(original.encoded().decodeToString().replace("/", "\\/").encodeToByteArray().size > 1_000_000)
        val store = SchoolEventsStore(root)
        store.save(accepted)
        assertEquals(accepted, store.loadAll()[2032]?.payload)
    }

    @Test fun oldSavedResultWithoutResponseETagCanLoad() {
        val store = SchoolEventsStore(root)
        store.save(payload(listOf(event())), fetchedAt = Instant.ofEpochSecond(1))
        val restored = assertNotNull(store.loadAll()[2032])
        assertNull(restored.apiETag)
        assertEquals(listOf(event()), restored.payload.events)
    }

    @Test fun notModifiedRequiresMatchingSavedValidatorAndEmptyBody() {
        val tag = "W/\"fictional-response-v1\""
        val empty = ByteArray(0)
        assertTrue(SchoolEventsResponse.isNotModified(304, empty, tag, tag, true))
        assertTrue(SchoolEventsResponse.isNotModified(304, empty, tag, tag.removePrefix("W/"), true))
        assertFalse(SchoolEventsResponse.isNotModified(200, "{}".encodeToByteArray(), tag, tag, true))
        rejects { SchoolEventsResponse.isNotModified(304, empty, tag, "W/\"other\"", true) }
        rejects { SchoolEventsResponse.isNotModified(304, empty, tag, tag, false) }
        rejects { SchoolEventsResponse.isNotModified(304, "x".encodeToByteArray(), tag, tag, true) }
        assertFalse(SchoolEventsResponse.validETag("W/\"bad\r\nvalidator\""))
    }

    @Test fun weekdayTagRequiresAnExplicitWeekday() {
        SchoolEventsPayload.decode(payload(listOf(event(title = "月曜日授業", tag = "曜日振替"))).encoded(), 2032)
        rejects { SchoolEventsPayload.decode(payload(listOf(event(tag = "曜日振替"))).encoded(), 2032) }
    }

    @Test fun weekdayInstructionDecidesInsteadOfTheTitleAndAnUnknownOneRejectsTheResponse() {
        fun body(instruction: String?, title: String = "架空振替日", tag: String = "曜日振替", version: String = "v2"): ByteArray {
            val extra = instruction?.let { ",\"timetable\":$it" }.orEmpty()
            val dates = "\"startDate\":\"2032-10-04\",\"endDate\":\"2032-10-04\""
            val fields = if (version == "v2") "\"eventId\":\"fictional-1\",\"ranges\":[{$dates}]" else dates
            return ("{\"version\":\"$version\",\"schoolYear\":2032,\"sourcePdfSha256\":\"$hash\",\"events\":[{" +
                "$fields,\"title\":\"$title\",\"tag\":\"$tag\"$extra}]}").encodeToByteArray()
        }
        fun weekday(data: ByteArray): Int? {
            val payload = SchoolEventsPayload.decode(data, 2032)
            // The saved copy is encoded again, so the instruction must survive that.
            val saved = SchoolEventsPayload.decode(payload.encoded(), 2032)
            assertEquals(payload, saved)
            assertEquals(payload.projectedEvents, saved.projectedEvents)
            return payload.projectedEvents.first().classification?.scheduleDay
        }
        for (day in 1..5) assertEquals(day, weekday(body("{\"type\":\"weekday\",\"weekday\":$day}")))
        assertEquals(4, weekday(body("{\"type\":\"weekday\",\"weekday\":4}", title = "月曜日授業")))
        assertEquals(1, weekday(body(null, title = "月曜日授業")))
        assertEquals(1, weekday(body(null, title = "月曜日授業", version = "v1")))
        // An instruction this app does not know is never replaced by the title.
        for (instruction in listOf(
            "{\"type\":\"future\"}", "{\"type\":\"future\",\"weekday\":1}", "{\"type\":\"weekday\"}",
            "{\"type\":\"weekday\",\"weekday\":0}", "{\"type\":\"weekday\",\"weekday\":6}",
            "{\"type\":\"weekday\",\"weekday\":\"1\"}", "\"weekday\"", "{}",
        )) rejects { weekday(body(instruction, title = "月曜日授業")) }
        rejects { weekday(body(null)) }
        rejects { weekday(body("{\"type\":\"weekday\",\"weekday\":1}", tag = "行事")) }
    }

    @Test fun identifiedCalendarPreservesOneOccurrenceAndProjectsSplitRanges() {
        val item = SchoolEventsPayload.IdentifiedEvent(
            "fixed-test-001", "架空分割試験", "テスト",
            listOf(
                SchoolEventsPayload.Range("2032-06-04", "2032-06-04"),
                SchoolEventsPayload.Range("2032-06-07", "2032-06-09"),
            ),
        )
        val data = SchoolEventsPayload(2032, hash, null, listOf(item)).encoded()
        val validated = SchoolEventsPayload.decode(data, 2032, SchoolEventsFormat.v2)
        assertEquals(listOf(item), validated.identifiedEvents)
        assertEquals(listOf("2032-06-04", "2032-06-07"), validated.projectedEvents.map { it.date })
        assertEquals(listOf(null, "2032-06-09"), validated.projectedEvents.map { it.endDate })
        assertEquals(listOf<String?>("テスト", "テスト"), validated.projectedEvents.map { it.apiTag })
        rejects { SchoolEventsPayload.decode(data, 2032, SchoolEventsFormat.v1) }
        val store = SchoolEventsStore(root)
        store.save(validated)
        assertEquals(listOf(item), store.loadAll()[2032]?.payload?.identifiedEvents)
    }

    @Test fun identifiedCalendarRejectsInvalidIDAndRangesButAcceptsReviewedEmptyPayload() {
        val valid = SchoolEventsPayload.IdentifiedEvent(
            "fixed-1", "架空予定", "行事", listOf(SchoolEventsPayload.Range("2032-06-04", "2032-06-07")),
        )
        fun wire(vararg events: SchoolEventsPayload.IdentifiedEvent) =
            SchoolEventsPayload(2032, "b".repeat(64), null, events.toList()).encoded()
        for (value in listOf(
            valid.copy(eventId = ""), valid.copy(eventId = "-fixed"), valid.copy(eventId = "f".repeat(129)),
            valid.copy(ranges = emptyList()),
            valid.copy(ranges = listOf(SchoolEventsPayload.Range("2032-02-01", "2032-02-01"))),
            valid.copy(ranges = valid.ranges + valid.ranges),
            valid.copy(tag = "誤った種別"),
        )) rejects { SchoolEventsPayload.decode(wire(value), 2032, SchoolEventsFormat.v2) }
        rejects { SchoolEventsPayload.decode(wire(valid, valid), 2032, SchoolEventsFormat.v2) }
        val empty = SchoolEventsPayload.decode(wire(), 2032, SchoolEventsFormat.v2)
        assertEquals(emptyList(), empty.identifiedEvents)
        assertTrue(empty.projectedEvents.isEmpty())
    }

    @Test fun tagsDecideTheTimetableClassification() {
        val expected = mapOf(
            "授業なし" to EventType.noClass, "行事（授業なし）" to EventType.schoolEventNoClass, "補講日" to EventType.supplementary,
            "行事" to EventType.special, "テスト" to EventType.special, "行事（授業あり）" to EventType.special,
        )
        for ((tag, type) in expected) {
            assertEquals(type, payload(listOf(event(tag = tag))).projectedEvents.single().classification?.type)
        }
    }

    @Test fun legacyChecksNeverSupplyMissingUpdateTimes() {
        val checked = Instant.ofEpochMilli(1_965_000_360_000)
        val fetched = checked.minusSeconds(360)
        val rows = mutableMapOf(
            "events-checked:2033" to checked.toEpochMilli().toString(),
            "events-checked:2034" to checked.toEpochMilli().toString(),
            "events-fetched:2034" to fetched.toEpochMilli().toString(),
        )
        val expected = (2032..2034).associateWith { year ->
            val body = SourceStatusScenario.events(year)
            val tag = "\"sample-$year\""
            rows["events:$year"] = body.decodeToString()
            rows["events-etag:$year"] = tag
            SavedSchoolEvents(
                fetched.takeIf { year == 2034 }, SchoolEventsPayload.decode(body, year), tag,
                lastEventsCheckedAt = checked.takeUnless { year == 2032 },
            )
        }
        val store = SchoolEventsStore(root)
        LegacySchoolEvents { rows }.importInto(store)
        assertEquals(expected, store.loadAll())
        for (year in 2032..2033) {
            assertTrue(root.resolve("events-$year.json").readText().contains("\"fetchedAt\":\"1970-01-01T00:00:00Z\""))
        }
    }

    @Test fun checkTimeCopiedByAPublishedVersionIsForgottenOnce() {
        val copied = Instant.ofEpochMilli(1_965_000_360_000)
        val later = copied.plusSeconds(3600)
        val store = SchoolEventsStore(root)
        fun saved(year: Int, fetched: Instant?) = SavedSchoolEvents(
            fetched, SchoolEventsPayload.decode(SourceStatusScenario.events(year), year), "\"sample-$year\"",
            lastEventsCheckedAt = later,
        )
        // 2032 copied the check time, 2033 has since received new events, 2034 always knew its update.
        store.save(saved(2032, copied))
        store.save(saved(2033, later))
        store.save(saved(2034, copied))
        val rows = buildMap {
            for (year in 2032..2034) {
                put("events:$year", SourceStatusScenario.events(year).decodeToString())
                put("events-checked:$year", copied.toEpochMilli().toString())
            }
            put("events-fetched:2034", copied.toEpochMilli().toString())
        }
        repeat(2) {
            LegacySchoolEvents { rows }.importInto(store)
            assertEquals(mapOf(2032 to saved(2032, null), 2033 to saved(2033, later), 2034 to saved(2034, copied)), store.loadAll())
        }
    }

    @Test fun publishedEpochFileRetainsItsEventsValidatorAndCheck() {
        val store = SchoolEventsStore(root)
        val body = SourceStatusScenario.events(2032)
        val check = Instant.parse("2032-05-01T12:00:00Z")
        root.resolve("events-2032.json").writeText(
            """{"fetchedAt":"1970-01-01T00:00:00Z","payload":${body.decodeToString()},"apiETag":"\"sample\"","lastEventsCheckedAt":"$check"}""",
        )
        val expected = SavedSchoolEvents(null, SchoolEventsPayload.decode(body, 2032), "\"sample\"", lastEventsCheckedAt = check)
        assertEquals(mapOf(2032 to expected), store.loadAll())
    }

    @Test fun eventsSavedByVersion011StayUsable() {
        val body = "{\"version\":\"v1\",\"schoolYear\":2032,\"sourcePdfSha256\":\"$hash\",\"sourcePdfETag\":null," +
            "\"events\":[{\"startDate\":\"2032-04-01\",\"endDate\":\"2032-04-02\",\"title\":\"架空保存行事\",\"tag\":\"行事\"}]}"
        val rows = mapOf(
            "events:2032" to body, "events-etag:2032" to "W/\"fictional\"", "events-fetched:2032" to "1965000000000",
            "events-checked:2032" to "1965000360000", "events:2033" to "{damaged", "period" to "2032-1",
        )
        val legacy = LegacySchoolEvents { rows }
        val saved = SchoolEventsStore.read(temporary, SchoolEventsFormat.v2, legacy).available
        assertEquals(setOf(2032), saved.saved.keys)
        assertTrue(saved.failedYears.isEmpty())
        val restored = assertNotNull(saved.saved[2032])
        assertEquals("架空保存行事", restored.payload.events.single().title)
        assertEquals("W/\"fictional\"", restored.apiETag)
        assertEquals(Instant.ofEpochSecond(1_965_000_000), restored.fetchedAt)
        assertEquals(Instant.ofEpochSecond(1_965_000_360), restored.lastEventsCheckedAt)

        // Newer results are never replaced by the old rows.
        val store = SchoolEventsStore(temporary.resolve(SchoolEventsStore.directoryName))
        store.save(fictionalPayload(2032, "架空更新行事"))
        val reread = SchoolEventsStore.read(temporary, SchoolEventsFormat.v2, legacy).available
        assertEquals("架空更新行事", reread.saved[2032]?.payload?.events?.single()?.title)
        assertFalse(temporary.resolve(SchoolEventsStore.directoryName).resolve("events-2033.json").exists())
    }
}
