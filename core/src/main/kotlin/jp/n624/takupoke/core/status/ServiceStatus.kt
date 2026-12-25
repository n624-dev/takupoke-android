package jp.n624.takupoke.core.status

import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.status.StatusPresentation.Tone
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

enum class MonitoredService(val id: String, val functionalID: String, val featureIDs: List<String>) {
    api("9028864", "takupoke-api", listOf("events", "links", "mappings", "timetable-times")),
    authentication("9028865", "takunin", listOf("database", "oidc"));

    val title: String get() = if (this == api) tr("たくポケAPI") else tr("たくにん")
}

/** A service answer that does not follow its contract. */
class InvalidServiceStatusException(cause: Throwable? = null) : Exception("Invalid service status response", cause)

data class ServiceStatusSnapshot(val resources: Map<MonitoredService, Resource>) {
    enum class State(val rawValue: String) {
        operational("operational"), degraded("degraded"), downtime("downtime"), maintenance("maintenance"),
        notMonitored("not_monitored"), recovered("recovered"), recoveredDegraded("recovered_degraded"), unknown("unknown");

        val presentation: StatusPresentation
            get() = when (this) {
                operational -> StatusPresentation(tr("正常稼働"), Tone.good)
                degraded -> StatusPresentation(tr("一部機能に影響"), Tone.attention)
                downtime -> StatusPresentation(tr("停止中"), Tone.unavailable)
                maintenance -> StatusPresentation(tr("メンテナンス中"), Tone.attention)
                notMonitored -> StatusPresentation(tr("監視対象外"), Tone.neutral)
                recovered -> StatusPresentation(tr("障害から復旧"), Tone.attention)
                recoveredDegraded -> StatusPresentation(tr("一部機能の障害から復旧"), Tone.attention)
                unknown -> StatusPresentation(tr("未確認"), Tone.unknown)
            }

        companion object {
            fun of(rawValue: String?): State = entries.firstOrNull { it.rawValue == rawValue } ?: unknown
        }
    }

    /** [downtime] and [maintenance] are in seconds. */
    data class Day(val date: LocalDate, val state: State, val downtime: Double?, val maintenance: Double?) {
        val id: String get() = date.toString()
    }

    data class Update(val id: String, val message: String, val publishedAt: Instant, val state: String)

    data class Incident(
        val id: String,
        val reportedTitle: String?,
        val state: String,
        val startsAt: Instant?,
        val updates: List<Update>,
    ) {
        val title: String get() = reportedTitle ?: tr("障害情報")
        val resolved: Boolean get() = state == "resolved"
    }

    data class Resource(val state: State, val availability: Double?, val history: List<Day>, val incidents: List<Incident>)

    /** Where a day of the history grid is drawn. */
    data class DayFrame(val id: String, val x: Double, val y: Double, val width: Double, val height: Double)

    companion object {
        const val MAXIMUM_BYTES = 2 * 1024 * 1024

        /** The space between two days of the history grid, across and down. */
        const val HISTORY_SPACING_X = 3.0
        const val HISTORY_SPACING_Y = 4.0

        /** Past days are described in the past tense (#260); 「停止中」 belongs to the current state only. */
        fun historyPresentation(state: State): StatusPresentation {
            val current = state.presentation
            return when (state) {
                State.downtime -> StatusPresentation(tr("停止あり"), current.tone)
                State.degraded -> StatusPresentation(tr("一部機能に影響あり"), current.tone)
                State.maintenance -> StatusPresentation(tr("メンテナンスあり"), current.tone)
                else -> current
            }
        }

        /** The day of the history grid at a point: the one it lies in, or the nearest one across the space between days. */
        fun historyDay(x: Double, y: Double, frames: List<DayFrame>): String? = frames.mapNotNull { day ->
            val dx = maxOf(day.x - x, x - (day.x + day.width), 0.0)
            val dy = maxOf(day.y - y, y - (day.y + day.height), 0.0)
            if (dx > HISTORY_SPACING_X / 2 + 0.5 || dy > HISTORY_SPACING_Y / 2 + 0.5) null
            else day.id to dx * dx + dy * dy
        }.minByOrNull { it.second }?.first

        /** Better Stack's automatic report texts in plain Japanese (#260). An administrator's own text is shown as written. */
        fun incidentText(text: String): String {
            val value = text.trim()
            fun automatic(suffix: String) =
                value.length > suffix.length && value.endsWith(suffix) && '\n' !in value.dropLast(suffix.length)
            return when {
                automatic(" is down") -> tr("サービス障害")
                automatic(" went down.") -> tr("障害発生")
                automatic(" recovered.") -> tr("復旧")
                else -> text
            }
        }

        /**
         * Public JSON only. Page metadata is never a monitor probe timestamp, and the page-wide
         * aggregate includes unrelated services.
         * Contract: betterstack.com/docs/uptime/status-pages/subscribing-to-status-updates/subscribing-to-api/
         */
        fun decode(data: ByteArray, check: () -> Unit = {}): ServiceStatusSnapshot {
            if (data.size > MAXIMUM_BYTES) throw InvalidServiceStatusException()
            check()
            val document = decodeStatusJson(Document.serializer(), data)
            val links = document.data.relationships?.resources?.data
            if (document.data.type != "status_page" || document.data.id != "267223" || links == null) {
                throw InvalidServiceStatusException()
            }
            val nodes = document.included.groupBy { Reference(it.id, it.type) }
            val uniqueNode = { reference: Reference -> nodes[reference]?.singleOrNull() }
            val reports = document.data.relationships.statusReports?.data.orEmpty().toSet().filter { it.type == "status_report" }

            val resources = mutableMapOf<MonitoredService, Resource>()
            for (service in MonitoredService.entries) {
                check()
                val reference = Reference(service.id, "status_page_resource")
                if (links.count { it == reference } != 1) continue
                val value = uniqueNode(reference)?.attributes ?: continue
                if (value.resourceType != "Monitor") continue
                val state = State.of(value.status)
                // recovered is a history-only value, not a valid current status.
                val current = if (state == State.recovered || state == State.recoveredDegraded) State.unknown else state
                val incidents = reports.mapNotNull { report ->
                    check()
                    uniqueNode(report)?.let { incident(it, service, uniqueNode, check) }
                }
                resources[service] = Resource(
                    state = current,
                    availability = value.availability?.takeIf { it in 0.0..1.0 },
                    history = history(value.statusHistory.orEmpty()),
                    incidents = incidents.sortedWith(
                        compareByDescending<Incident> { it.startsAt ?: Instant.MIN }.thenBy { it.id },
                    ),
                )
            }
            return ServiceStatusSnapshot(resources)
        }

        /** A date listed twice is ambiguous, so that day is unknown. */
        private fun history(entries: List<History>): List<Day> = entries
            .mapNotNull { entry -> schoolDate(entry.day)?.let { it to entry } }
            .groupBy({ it.first }, { it.second })
            .map { (date, sameDay) ->
                val entry = sameDay.singleOrNull()
                if (entry == null) Day(date, State.unknown, null, null)
                else Day(date, State.of(entry.status), duration(entry.downtimeDuration), duration(entry.maintenanceDuration))
            }
            .sortedBy { it.date }

        private fun incident(
            node: Node, service: MonitoredService, uniqueNode: (Reference) -> Node?, check: () -> Unit,
        ): Incident? {
            val attributes = node.attributes ?: return null
            val affected = attributes.affectedResources.orEmpty().filter { it.statusPageResourceID == service.id }
            if (affected.isEmpty()) return null
            val references = node.relationships?.statusUpdates?.data.orEmpty().toSet().filter { it.type == "status_update" }
            val updates = references.mapNotNull { reference ->
                check()
                val update = uniqueNode(reference)?.attributes
                val published = date(update?.publishedAt)
                val message = update?.message
                val changed = update?.affectedResources.orEmpty().filter { it.statusPageResourceID == service.id }
                if (published == null || message == null || changed.isEmpty()) null
                else Update(reference.id, message.take(2_000), published, changed.singleOrNull()?.status ?: "unknown")
            }
            return Incident(
                id = node.id,
                reportedTitle = attributes.title?.take(300),
                state = affected.singleOrNull()?.status ?: "unknown",
                startsAt = date(attributes.startsAt),
                updates = updates.sortedWith(compareByDescending<Update> { it.publishedAt }.thenBy { it.id }),
            )
        }

        private fun duration(value: Double?): Double? = value?.takeIf { it.isFinite() && it >= 0 }

        private val dayPattern = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")

        private fun schoolDate(value: String): LocalDate? {
            if (!dayPattern.matches(value)) return null
            return try { LocalDate.parse(value) } catch (_: DateTimeException) { null }
        }

        private val datePattern =
            Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(\\.[0-9]{1,9})?(Z|[+-][0-9]{2}:[0-9]{2})")

        /** An RFC 3339 date and time, or null. */
        fun date(value: String?): Instant? {
            if (value == null || value.length > 40 || !datePattern.matches(value)) return null
            return try { OffsetDateTime.parse(value).toInstant() } catch (_: DateTimeException) { null }
        }
    }

    @Serializable
    private data class Document(val data: Node, val included: List<Node>)

    @Serializable
    private data class Reference(val id: String, val type: String)

    @Serializable
    private data class Relationship(val data: List<Reference>)

    @Serializable
    private data class Relationships(
        val resources: Relationship? = null,
        @SerialName("status_reports") val statusReports: Relationship? = null,
        @SerialName("status_updates") val statusUpdates: Relationship? = null,
    )

    @Serializable
    private data class Node(
        val id: String,
        val type: String,
        val attributes: Attributes? = null,
        val relationships: Relationships? = null,
    )

    @Serializable
    private data class Attributes(
        @SerialName("resource_type") val resourceType: String? = null,
        val status: String? = null,
        val availability: Double? = null,
        @SerialName("status_history") val statusHistory: List<History>? = null,
        val title: String? = null,
        @SerialName("starts_at") val startsAt: String? = null,
        @SerialName("affected_resources") val affectedResources: List<Affected>? = null,
        val message: String? = null,
        @SerialName("published_at") val publishedAt: String? = null,
    )

    @Serializable
    private data class History(
        val day: String,
        val status: String,
        @SerialName("downtime_duration") val downtimeDuration: Double? = null,
        @SerialName("maintenance_duration") val maintenanceDuration: Double? = null,
    )

    @Serializable
    private data class Affected(
        @SerialName("status_page_resource_id") val statusPageResourceID: String,
        val status: String,
    )
}

private val statusJson = Json { ignoreUnknownKeys = true }

/** Malformed JSON, invalid UTF-8 and missing fields are all an invalid response. */
internal fun <T> decodeStatusJson(serializer: DeserializationStrategy<T>, data: ByteArray): T = try {
    statusJson.decodeFromString(serializer, data.decodeToString(throwOnInvalidSequence = true))
} catch (error: CharacterCodingException) {
    throw InvalidServiceStatusException(error)
} catch (error: IllegalArgumentException) { // includes SerializationException
    throw InvalidServiceStatusException(error)
}

/** Successful receipt/revalidation times are not Better Stack's probe times. */
data class ServiceStatusCache(
    val retained: Map<MonitoredService, RetainedResource> = emptyMap(),
    val snapshot: ServiceStatusSnapshot? = null,
    val checkedAt: Instant? = null,
    val etag: String? = null,
    val failed: Boolean = false,
) {
    data class RetainedResource(val value: ServiceStatusSnapshot.Resource, val checkedAt: Instant)

    fun accept(snapshot: ServiceStatusSnapshot, etag: String?, at: Instant): ServiceStatusCache = ServiceStatusCache(
        retained = retained + snapshot.resources.mapValues { RetainedResource(it.value, at) },
        snapshot = snapshot, checkedAt = at, etag = etag, failed = false,
    )

    /** Accepts a 304 for the saved body. Only the resources present in that body are validated again. */
    fun revalidate(responseETag: String? = null, at: Instant): ServiceStatusCache {
        val saved = snapshot
        if (saved == null || etag.isNullOrEmpty()) throw InvalidServiceStatusException()
        if (responseETag != null && responseETag.removePrefix("W/") != etag.removePrefix("W/")) {
            throw InvalidServiceStatusException()
        }
        return accept(saved, etag, at)
    }

    fun recordFailure(): ServiceStatusCache = copy(failed = true)

    fun hasCurrentResource(service: MonitoredService, at: Instant): Boolean {
        if (failed || checkedAt == null || at < checkedAt) return false
        return at < checkedAt.plusSeconds(VALID_SECONDS) && snapshot?.resources?.get(service) != null
    }

    fun presentation(service: MonitoredService, at: Instant): StatusPresentation {
        val resource = snapshot?.resources?.get(service)
        if (resource == null || !hasCurrentResource(service, at)) {
            return StatusPresentation(
                tr("現在の状況は未確認"), Tone.unknown,
                if (retained[service] == null) null else tr("前回取得した情報を詳細で確認できます。"),
            )
        }
        return resource.state.presentation
    }

    companion object {
        const val VALID_SECONDS = 180L
    }
}
