package jp.n624.takupoke.core.status

import java.time.Instant
import jp.n624.takupoke.core.status.ServiceStatusSnapshot.State
import jp.n624.takupoke.core.status.StatusPresentation.Tone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class ServiceStatusTest {
    private val now = Instant.ofEpochSecond(1_800_000_000)

    private fun json(value: Any?): JsonElement = when (value) {
        null -> JsonNull
        is String -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value)
        is List<*> -> JsonArray(value.map(::json))
        is Map<*, *> -> JsonObject(value.entries.associate { it.key as String to json(it.value) })
        else -> error("Unsupported value")
    }

    private fun node(id: String, type: String, attributes: Map<String, Any?>, updates: List<Any>? = null): Map<String, Any?> =
        mapOf("id" to id, "type" to type, "attributes" to attributes) +
            if (updates == null) emptyMap() else mapOf("relationships" to mapOf("status_updates" to mapOf("data" to updates)))

    private fun monitor(id: String, attributes: Map<String, Any?>) = node(id, "status_page_resource", attributes)

    private fun resource(id: String, status: String = "operational") = monitor(
        id,
        mapOf(
            "resource_type" to "Monitor", "status" to status, "availability" to 0.999806,
            "public_name" to "架空サービス", "status_history" to emptyList<Any>(),
        ),
    )

    private fun reference(id: String, type: String = "status_page_resource") = mapOf("id" to id, "type" to type)

    private fun affected(id: String, status: String) = listOf(mapOf("status_page_resource_id" to id, "status" to status))

    private fun payload(
        nodes: List<Any>,
        references: List<Any> = listOf(reference("9028864"), reference("9028865")),
        reports: List<Any> = emptyList(),
        page: String = "267223",
    ): ByteArray = json(
        mapOf(
            "data" to mapOf(
                "id" to page, "type" to "status_page", "attributes" to mapOf("aggregate_state" to "downtime"),
                "relationships" to mapOf(
                    "resources" to mapOf("data" to references),
                    "status_reports" to mapOf("data" to reports),
                ),
            ),
            "included" to nodes,
        ),
    ).toString().encodeToByteArray()

    @Test
    fun usesLinkedIDsAndIgnoresUnrelatedOutageAndNames() {
        val value = ServiceStatusSnapshot.decode(
            payload(listOf(resource("unrelated", "downtime"), resource("9028865"), resource("9028864"))),
        )
        assertEquals(2, value.resources.size)
        assertEquals(State.operational, value.resources[MonitoredService.api]?.state)
        assertEquals(State.operational, value.resources[MonitoredService.authentication]?.state)
        assertEquals(0.999806, value.resources[MonitoredService.api]?.availability)
    }

    @Test
    fun unlinkedMissingDuplicateWrongTypeAndUnknownStateNeverBecomeHealthy() {
        val api = resource("9028864")
        val cases = listOf(
            payload(listOf(api), references = emptyList()) to null,
            payload(emptyList()) to null,
            payload(listOf(api, api)) to null,
            payload(listOf(api), references = listOf(reference("9028864"), reference("9028864"))) to null,
            payload(listOf(node("9028864", "status_page_section", mapOf("status" to "operational")))) to null,
            payload(listOf(resource("9028864", "new_unknown_state"))) to State.unknown,
            payload(listOf(resource("9028864", "recovered"))) to State.unknown,
        )
        for ((data, expected) in cases) {
            val value = ServiceStatusSnapshot.decode(data)
            assertEquals(expected, value.resources[MonitoredService.api]?.state)
            val cache = ServiceStatusCache().accept(value, null, now)
            assertEquals(Tone.unknown, cache.presentation(MonitoredService.api, now).tone)
        }
    }

    @Test
    fun historyKeepsUnmonitoredRecoveryAndUnknownDaysWithoutInventingDates() {
        val history = listOf(
            mapOf("day" to "2032-04-03", "status" to "recovered", "downtime_duration" to 360.5),
            mapOf("day" to "2032-04-01", "status" to "not_monitored"),
            mapOf("day" to "2032-04-02", "status" to "unexpected"),
            mapOf("day" to "2032-02-31", "status" to "operational"),
            mapOf("day" to "2032-04-04", "status" to "operational"),
            mapOf("day" to "2032-04-04", "status" to "downtime"),
        )
        val attributes = mapOf(
            "resource_type" to "Monitor", "status" to "operational", "status_history" to history, "availability" to 99.95,
        )
        val value = assertNotNull(
            ServiceStatusSnapshot.decode(payload(listOf(monitor("9028864", attributes)))).resources[MonitoredService.api],
        )
        assertEquals(listOf("2032-04-01", "2032-04-02", "2032-04-03", "2032-04-04"), value.history.map { it.id })
        assertEquals(listOf(State.notMonitored, State.unknown, State.recovered, State.unknown), value.history.map { it.state })
        assertEquals(360.5, value.history[2].downtime)
        assertNull(value.availability, "Do not guess whether an invalid fraction means a percentage")
    }

    @Test
    fun resolvedIncidentWithNullEndAndUnsortedUpdatesUsesRelationships() {
        fun report(affected: List<Any>) = node(
            "report", "status_report",
            mapOf(
                "title" to "架空サービス is down", "ends_at" to null, "aggregate_state" to "resolved",
                "starts_at" to "2032-04-01T00:00:00.000Z", "affected_resources" to affected,
            ),
            updates = listOf(reference("down", "status_update"), reference("up", "status_update")),
        )
        fun update(id: String, message: String, time: String, status: String) = node(
            id, "status_update",
            mapOf("message" to message, "published_at" to time, "affected_resources" to affected("9028864", status)),
        )
        val down = update("down", "架空サービス停止", "2032-04-01T00:00:00Z", "downtime")
        val up = update("up", "架空サービス復旧", "2032-04-01T00:06:00.000Z", "resolved")
        val unrelated = node(
            "unrelated", "status_report", mapOf("title" to "別の架空サービス停止", "affected_resources" to affected("other", "downtime")),
        )
        val value = ServiceStatusSnapshot.decode(
            payload(
                listOf(resource("9028864"), resource("9028865"), report(affected("9028864", "resolved")), down, up, unrelated),
                reports = listOf(reference("report", "status_report"), reference("unrelated", "status_report")),
            ),
        )
        val incident = assertNotNull(value.resources[MonitoredService.api]).incidents.single()
        assertTrue(incident.resolved)
        assertEquals(listOf("up", "down"), incident.updates.map { it.id })
        assertTrue(assertNotNull(value.resources[MonitoredService.authentication]).incidents.isEmpty())

        val conflicted = ServiceStatusSnapshot.decode(
            payload(
                listOf(resource("9028864"), report(affected("9028864", "resolved") + affected("9028864", "downtime"))),
                reports = listOf(reference("report", "status_report")),
            ),
        )
        val ambiguous = assertNotNull(conflicted.resources[MonitoredService.api]).incidents.first()
        assertEquals("unknown", ambiguous.state)
        assertFalse(ambiguous.resolved)
    }

    @Test
    fun largePublicPageRetainsUniqueReferencesAndRejectsAmbiguity() {
        val reportCount = 160
        val reports = mutableListOf<Any>()
        val nodes = mutableListOf<Any>(resource("9028864"), resource("9028865"))
        val resolved = affected("9028864", "resolved")
        for (index in 0 until reportCount) {
            val id = "fictional-report-$index"
            val updateIDs = (0 until 6).map { "$id-$it" }
            reports += reference(id, "status_report")
            nodes += node(
                id, "status_report",
                mapOf("title" to "架空障害", "affected_resources" to resolved, "starts_at" to "2032-04-01T00:00:00Z"),
                updates = updateIDs.map { reference(it, "status_update") },
            )
            updateIDs.forEachIndexed { number, updateID ->
                val update = node(
                    updateID, "status_update",
                    mapOf(
                        "message" to "架空の経過", "affected_resources" to resolved,
                        "published_at" to if (number == 5) "invalid" else "2032-04-01T00:00:00.123Z",
                    ),
                )
                nodes += update
                // The same update twice is ambiguous. The same ID with another type is not.
                if (index == 0 && number == 0) nodes += update
                if (index == 0 && number == 1) nodes += monitor(updateID, mapOf("status" to "downtime"))
            }
        }
        val data = payload(nodes, reports = reports)
        assertTrue(data.size < ServiceStatusSnapshot.MAXIMUM_BYTES)
        val snapshot = ServiceStatusSnapshot.decode(data)
        val incidents = assertNotNull(snapshot.resources[MonitoredService.api]).incidents
        assertEquals(reportCount, incidents.size)
        assertEquals((1..4).map { "fictional-report-0-$it" }, incidents.first().updates.map { it.id })
        assertTrue(incidents.drop(1).all { it.updates.size == 5 })
        assertEquals(emptyList(), snapshot.resources[MonitoredService.authentication]?.incidents)
    }

    @Test
    fun cacheFailureExpiryAndClockRollbackRetainEvidenceButNotCurrentNormal() {
        val snapshot = ServiceStatusSnapshot.decode(payload(listOf(resource("9028864"))))
        assertFailsWith<InvalidServiceStatusException> { ServiceStatusCache().revalidate(at = now) }
        var cache = ServiceStatusCache().accept(snapshot, null, now)
        // An unsolicited 304 must not renew unvalidated evidence.
        assertFailsWith<InvalidServiceStatusException> { cache.revalidate(at = now) }
        cache = cache.accept(snapshot, "\"fictional\"", now)
        assertFailsWith<InvalidServiceStatusException> { cache.revalidate("\"different\"", now.plusSeconds(1)) }
        assertEquals(now, cache.checkedAt)
        cache = cache.revalidate("W/\"fictional\"", now)
        assertEquals(Tone.good, cache.presentation(MonitoredService.api, now).tone)
        for (date in listOf(now.plusSeconds(180), now.minusSeconds(1))) {
            assertEquals(Tone.unknown, cache.presentation(MonitoredService.api, date).tone)
        }
        cache = cache.recordFailure()
        assertEquals(snapshot, cache.snapshot)
        assertEquals(now, cache.checkedAt)
        assertEquals(Tone.unknown, cache.presentation(MonitoredService.api, now).tone)
        val later = now.plusSeconds(200)
        cache = cache.revalidate(at = later)
        assertEquals(later, cache.checkedAt)
        assertEquals(Tone.good, cache.presentation(MonitoredService.api, later).tone)
        assertEquals(Tone.unknown, cache.presentation(MonitoredService.authentication, later).tone)
    }

    @Test
    fun missingResourcesKeepTheirPreviousHistoryWithoutRevalidatingThem() {
        val original = ServiceStatusSnapshot.decode(payload(listOf(resource("9028864"), resource("9028865"))))
        var cache = ServiceStatusCache().accept(original, "\"first\"", now)
        val partial = ServiceStatusSnapshot.decode(payload(listOf(resource("9028865", "downtime"))))
        val later = now.plusSeconds(10)
        cache = cache.accept(partial, "\"partial\"", later)
        assertEquals(Tone.unknown, cache.presentation(MonitoredService.api, later).tone)
        assertEquals(Tone.unavailable, cache.presentation(MonitoredService.authentication, later).tone)
        assertEquals(original.resources[MonitoredService.api], cache.retained[MonitoredService.api]?.value)
        assertEquals(now, cache.retained[MonitoredService.api]?.checkedAt)
        cache = cache.revalidate(at = later.plusSeconds(10))
        assertEquals(now, cache.retained[MonitoredService.api]?.checkedAt)
        assertEquals(later.plusSeconds(10), cache.retained[MonitoredService.authentication]?.checkedAt)
        assertFalse(cache.hasCurrentResource(MonitoredService.api, later.plusSeconds(10)))
        val ambiguous = ServiceStatusSnapshot.decode(payload(listOf(resource("9028864"), resource("9028864"))))
        cache = cache.accept(ambiguous, null, later.plusSeconds(20))
        assertEquals(original.resources[MonitoredService.api], cache.retained[MonitoredService.api]?.value)
        assertEquals(Tone.unknown, cache.presentation(MonitoredService.api, later.plusSeconds(20)).tone)
    }

    @Test
    fun invalidEnvelopeAndOversizedResponseAreRejected() {
        val oversized = ByteArray(ServiceStatusSnapshot.MAXIMUM_BYTES + 1) { 32 }
        val invalid = listOf("{}".encodeToByteArray(), payload(listOf(resource("9028864")), page = "another-page"), oversized)
        for (data in invalid) assertFailsWith<InvalidServiceStatusException> { ServiceStatusSnapshot.decode(data) }
    }

    @Test
    fun monitorStalenessFieldAndPageMetadataAreNotProbeDates() {
        val attributes = mapOf(
            "resource_type" to "Monitor", "status" to "operational",
            "status_not_updated_since" to "2032-04-01T00:00:00Z", "updated_at" to "2032-04-01T00:00:00Z",
        )
        val value = ServiceStatusSnapshot.decode(payload(listOf(monitor("9028864", attributes))))
        val cache = ServiceStatusCache().accept(value, null, now)
        assertEquals(now, cache.checkedAt)
        assertEquals(State.operational, cache.snapshot?.resources?.get(MonitoredService.api)?.state)
    }

    @Test
    fun aHistoryTapChoosesTheDayItLiesInOrTheNearestAcrossTheSpace() {
        // Two rows of three days, 14 by 20 points, with the spacing of the grid.
        val stepX = 14 + ServiceStatusSnapshot.HISTORY_SPACING_X
        val stepY = 20 + ServiceStatusSnapshot.HISTORY_SPACING_Y
        val frames = (0 until 6).map {
            ServiceStatusSnapshot.DayFrame("day$it", (it % 3) * stepX, (it / 3) * stepY, 14.0, 20.0)
        }
        fun day(x: Double, y: Double) = ServiceStatusSnapshot.historyDay(x, y, frames)
        assertEquals("day0", day(0.0, 0.0))
        assertEquals("day0", day(13.9, 19.9))
        assertEquals("day1", day(17.1, 10.0))
        assertEquals("day4", day(24.0, 34.0))
        // Between two days across, and between two rows.
        assertEquals("day0", day(15.0, 10.0))
        assertEquals("day1", day(16.0, 10.0))
        assertEquals("day0", day(7.0, 21.0))
        assertEquals("day3", day(7.0, 23.0))
        // Every point between the days belongs to one of them, also where four meet.
        for (x in 0..96) for (y in 0..88) assertNotNull(day(x / 2.0, y / 2.0), "${x / 2.0}, ${y / 2.0}")
        // Beside the grid, below it, and where the last row has no day.
        assertNull(day(60.0, 10.0))
        assertNull(day(-10.0, 10.0))
        assertNull(day(7.0, 60.0))
        assertNull(ServiceStatusSnapshot.historyDay(41.0, 34.0, frames.dropLast(1)))
        assertNull(ServiceStatusSnapshot.historyDay(0.0, 0.0, emptyList()))
    }

    @Test
    fun pastDaysUsePastTenseAndAutomaticReportsArePlain() {
        val titles = mapOf(
            State.downtime to "停止あり", State.degraded to "一部機能に影響あり", State.maintenance to "メンテナンスあり",
            State.operational to "正常稼働", State.recovered to "障害から復旧", State.recoveredDegraded to "一部機能の障害から復旧",
            State.notMonitored to "監視対象外", State.unknown to "未確認",
        )
        for (state in State.entries) assertEquals(titles[state], ServiceStatusSnapshot.historyPresentation(state).title)
        assertEquals(Tone.unavailable, ServiceStatusSnapshot.historyPresentation(State.downtime).tone)
        val texts = mapOf(
            "Takupoke API is down" to "サービス障害", "Takupoke API went down." to "障害発生",
            " Takupoke API recovered.\n" to "復旧",
            "架空の管理者による説明\nこれは is down" to "架空の管理者による説明\nこれは is down",
            " is down" to " is down", "架空の点検を行いました。" to "架空の点検を行いました。",
        )
        for ((text, expected) in texts) assertEquals(expected, ServiceStatusSnapshot.incidentText(text))
    }

    @Test
    fun datesNeedSecondsAndAZone() {
        assertEquals(Instant.parse("2032-04-01T00:00:00.123Z"), ServiceStatusSnapshot.date("2032-04-01T09:00:00.123+09:00"))
        for (value in listOf(null, "", "2032-04-01", "2032-04-01T00:00Z", "2032-04-01T00:00:00", "2032-02-31T00:00:00Z")) {
            assertNull(ServiceStatusSnapshot.date(value))
        }
    }
}
