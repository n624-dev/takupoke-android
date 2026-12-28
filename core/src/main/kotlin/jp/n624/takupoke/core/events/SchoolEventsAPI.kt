package jp.n624.takupoke.core.events

import jp.n624.takupoke.core.l10n.tr
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonArrayBuilder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.text.BreakIterator
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate

sealed class SchoolEventsError(private val key: String) : Exception(key) {
    class InvalidResponse : SchoolEventsError("学校行事APIの内容を確認できません。")
    class Unavailable : SchoolEventsError("学校行事を取得できませんでした。通信状態を確認して再試行してください。")
    class UnsupportedYear : SchoolEventsError("この年度の学校行事はAPIでまだ公開されていません。")
    class Storage : SchoolEventsError("学校行事を保存できませんでした。端末の空き容量を確認して再試行してください。")
    class Cancelled : SchoolEventsError("学校行事の取得を中止しました。")

    override val message: String get() = tr(key)
}

enum class SchoolEventsFormat { v1, v2 }

/** A validated response of `/events`. Build it with [decode], or with a constructor in tests. */
@ConsistentCopyVisibility
data class SchoolEventsPayload private constructor(
    val version: String,
    val schoolYear: Int,
    val sourcePdfSha256: String,
    val sourcePdfETag: String?,
    private val legacyEvents: List<Event>?,
    val identifiedEvents: List<IdentifiedEvent>?,
) {
    constructor(version: String, schoolYear: Int, sourcePdfSha256: String, sourcePdfETag: String?, events: List<Event>) :
        this(version, schoolYear, sourcePdfSha256, sourcePdfETag, events, null)

    constructor(schoolYear: Int, sourcePdfSha256: String, sourcePdfETag: String?, identifiedEvents: List<IdentifiedEvent>) :
        this(SchoolEventsFormat.v2.name, schoolYear, sourcePdfSha256, sourcePdfETag, null, identifiedEvents)

    data class Event(
        val startDate: String,
        val endDate: String,
        val title: String,
        val tag: String,
        /** Carried over from the v2 event this date range belongs to; v1 has no such field. */
        val timetable: TimetableInstruction? = null,
    )

    /**
     * How the timetable changes on the event's dates, separate from the event's title.
     * Only a weekday is known. Any other instruction makes the whole response invalid, so that
     * the previously saved events stay in use instead of a guess.
     */
    data class TimetableInstruction(val type: String, val weekday: Int?) {
        val replacementWeekday: Int? get() = weekday?.takeIf { type == "weekday" && it in 1..5 }
    }

    data class Range(val startDate: String, val endDate: String)

    data class IdentifiedEvent(
        val eventId: String,
        val title: String,
        val tag: String,
        val ranges: List<Range>,
        val timetable: TimetableInstruction? = null,
    ) {
        val id: String get() = eventId
    }

    val format: SchoolEventsFormat? get() = SchoolEventsFormat.entries.firstOrNull { it.name == version }

    val events: List<Event> = legacyEvents ?: identifiedEvents.orEmpty().flatMap { event ->
        event.ranges.map { Event(it.startDate, it.endDate, event.title, event.tag, event.timetable) }
    }

    fun encoded(): ByteArray = EventsJson.encode(toJson())

    internal fun toJson(): JsonObject = buildJsonObject {
        put("version", version)
        put("schoolYear", schoolYear)
        put("sourcePdfSha256", sourcePdfSha256)
        sourcePdfETag?.let { put("sourcePdfETag", it) }
        putJsonArray("events") {
            if (identifiedEvents != null) identifiedEvents.forEach { addIdentified(it) }
            else legacyEvents.orEmpty().forEach { event ->
                addJsonObject {
                    putDates(event.startDate, event.endDate)
                    put("title", event.title)
                    put("tag", event.tag)
                }
            }
        }
    }

    private fun JsonArrayBuilder.addIdentified(event: IdentifiedEvent) = addJsonObject {
        put("eventId", event.eventId)
        put("title", event.title)
        put("tag", event.tag)
        putJsonArray("ranges") { event.ranges.forEach { addJsonObject { putDates(it.startDate, it.endDate) } } }
        event.timetable?.let { instruction ->
            putJsonObject("timetable") {
                put("type", instruction.type)
                instruction.weekday?.let { put("weekday", it) }
            }
        }
    }

    private fun JsonObjectBuilder.putDates(start: String, end: String) {
        put("startDate", start)
        put("endDate", end)
    }

    private fun isValid(requestedYear: Int): Boolean {
        val format = format ?: return false
        if (schoolYear != requestedYear || schoolYear !in 1900..9998) return false
        if (!SchoolEventsSourceStatus.isHash(sourcePdfSha256)) return false
        if (sourcePdfETag != null && !validETag(sourcePdfETag)) return false
        if (format == SchoolEventsFormat.v1) {
            if (legacyEvents == null || legacyEvents.isEmpty() || legacyEvents.size > 2_000) return false
        } else if (!validIdentifiedEvents()) return false
        val year = LocalDate.of(schoolYear, 4, 1)..LocalDate.of(schoolYear + 1, 3, 31)
        return events.all { event ->
            val start = calendarDay(event.startDate)
            val end = calendarDay(event.endDate)
            start != null && end != null && start in year && end in year && start <= end &&
                validContent(event.title, event.tag, event.timetable)
        }
    }

    private fun validIdentifiedEvents(): Boolean {
        if (identifiedEvents == null || identifiedEvents.size > 2_000) return false
        val ids = mutableSetOf<String>()
        return identifiedEvents.all { event ->
            validEventID(event.eventId) && ids.add(event.eventId) && event.ranges.isNotEmpty() &&
                validContent(event.title, event.tag, event.timetable) &&
                event.ranges.zipWithNext().all { (previous, next) -> previous.endDate < next.startDate }
        } && identifiedEvents.sumOf { it.ranges.size.toLong() } <= 2_000
    }

    companion object {
        const val maximumBytes = 1_000_000

        val supportedTags = setOf(
            "授業なし", "曜日振替", "補講日", "行事（授業なし）", "行事（授業あり）",
            "行事", "行事（時間割変更）", "テスト", "テスト返却", "行事メモ",
        )

        fun decode(data: ByteArray, requestedYear: Int, requestedFormat: SchoolEventsFormat? = null): SchoolEventsPayload {
            if (data.size > maximumBytes) throw SchoolEventsError.InvalidResponse()
            val payload = try {
                fromJson(EventsJson.parse(data))
            } catch (_: EventsJson.Malformed) {
                throw SchoolEventsError.InvalidResponse()
            }
            if (requestedFormat != null && payload.format != requestedFormat || !payload.isValid(requestedYear)) {
                throw SchoolEventsError.InvalidResponse()
            }
            return payload
        }

        internal fun fromJson(value: JsonObject): SchoolEventsPayload {
            val version = EventsJson.string(value["version"])
            val year = EventsJson.int(value["schoolYear"])
            val hash = EventsJson.string(value["sourcePdfSha256"])
            val etag = EventsJson.optional(value["sourcePdfETag"], EventsJson::string)
            val events = EventsJson.arrayOf(value["events"])
            return if (version == SchoolEventsFormat.v2.name) SchoolEventsPayload(year, hash, etag, identified(events))
            else SchoolEventsPayload(version, year, hash, etag, legacy(events))
        }

        private fun legacy(events: JsonArray): List<Event> = events.map { item ->
            val event = EventsJson.objectOf(item)
            Event(
                EventsJson.string(event["startDate"]), EventsJson.string(event["endDate"]),
                EventsJson.string(event["title"]), EventsJson.string(event["tag"]),
            )
        }

        private fun identified(events: JsonArray): List<IdentifiedEvent> = events.map { item ->
            val event = EventsJson.objectOf(item)
            IdentifiedEvent(
                eventId = EventsJson.string(event["eventId"]),
                title = EventsJson.string(event["title"]),
                tag = EventsJson.string(event["tag"]),
                ranges = EventsJson.arrayOf(event["ranges"]).map { value ->
                    val range = EventsJson.objectOf(value)
                    Range(EventsJson.string(range["startDate"]), EventsJson.string(range["endDate"]))
                },
                timetable = EventsJson.optional(event["timetable"]) { value ->
                    val instruction = EventsJson.objectOf(value)
                    TimetableInstruction(
                        EventsJson.string(instruction["type"]),
                        EventsJson.optional(instruction["weekday"], EventsJson::int),
                    )
                },
            )
        }

        private fun validContent(title: String, tag: String, timetable: TimetableInstruction?): Boolean {
            if (title.isBlank() || characterCount(title) > 200 || tag !in supportedTags) return false
            if (tag != "曜日振替") return timetable == null
            return replacementWeekday(title, timetable) != null
        }

        /**
         * The instruction decides when there is one, even an unusable one; the title is read only
         * for responses without it (v1, and v2 saved before the field existed).
         */
        internal fun replacementWeekday(title: String, timetable: TimetableInstruction?): Int? =
            if (timetable != null) timetable.replacementWeekday else overrideDay(title)

        private fun overrideDay(title: String): Int? {
            val value = title.trim()
            if (value.length != 5 || !value.endsWith("曜日授業")) return null
            return ("月火水木金".indexOf(value[0]) + 1).takeIf { it > 0 }
        }

        fun validEventID(id: String): Boolean = eventID.matches(id)

        private val eventID = Regex("[0-9A-Za-z][0-9A-Za-z._-]{0,127}")

        private fun validETag(value: String): Boolean =
            characterCount(value) in 3..256 && value.first() == '"' && value.last() == '"' &&
                value.substring(1, value.length - 1).none { it == '"' || it == '\r' || it == '\n' }

        /** Characters as a person counts them, like the limit of the API's other clients. */
        private fun characterCount(value: String): Int {
            if (value.length <= 200) return value.length
            val characters = BreakIterator.getCharacterInstance()
            characters.setText(value)
            var count = 0
            while (characters.next() != BreakIterator.DONE) count++
            return count
        }

        internal fun calendarDay(value: String): LocalDate? {
            if (!day.matches(value)) return null
            return try {
                LocalDate.of(value.substring(0, 4).toInt(), value.substring(5, 7).toInt(), value.substring(8).toInt())
            } catch (_: DateTimeException) {
                null
            }
        }

        private val day = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")
    }
}

/**
 * [fetchedAt] is when the events themselves last changed, [lastEventsCheckedAt] the last successful
 * 200 or 304 check.
 */
data class SavedSchoolEvents(
    val fetchedAt: Instant?,
    val payload: SchoolEventsPayload,
    val apiETag: String?,
    val responseDataVersion: String? = null,
    val lastEventsCheckedAt: Instant? = null,
) {
    /**
     * The API binds dataVersion to the hash of the events JSON, also carried inside its weak ETag. Other
     * validators do not identify a data version; the source PDF's hash is never used in its place.
     */
    val dataVersion: String?
        get() {
            if (responseDataVersion != null && SchoolEventsSourceStatus.isDataVersion(responseDataVersion)) return responseDataVersion
            if (apiETag == null || !SchoolEventsResponse.validETag(apiETag)) return null
            val hash = apiETag.removePrefix("W/").removeSurrounding("\"")
            return if (SchoolEventsSourceStatus.isHash(hash)) "sha256-$hash" else null
        }

    internal fun toJson(): JsonObject = buildJsonObject {
        // Older readers require an instant, and published files use the epoch for unknown.
        put("fetchedAt", (fetchedAt ?: Instant.EPOCH).toString())
        put("payload", payload.toJson())
        apiETag?.let { put("apiETag", it) }
        responseDataVersion?.let { put("responseDataVersion", it) }
        lastEventsCheckedAt?.let { put("lastEventsCheckedAt", it.toString()) }
    }

    companion object {
        internal fun fromJson(value: JsonObject) = SavedSchoolEvents(
            fetchedAt = EventsJson.instant(value["fetchedAt"]).takeUnless { it == Instant.EPOCH },
            payload = SchoolEventsPayload.fromJson(EventsJson.objectOf(value["payload"])),
            apiETag = EventsJson.optional(value["apiETag"], EventsJson::string),
            responseDataVersion = EventsJson.optional(value["responseDataVersion"], EventsJson::string),
            // Only a hint for the next check: a damaged value must not cost the events.
            lastEventsCheckedAt = try {
                EventsJson.optional(value["lastEventsCheckedAt"], EventsJson::instant)
            } catch (_: EventsJson.Malformed) {
                null
            },
        )
    }
}

object SchoolEventsResponse {
    private val entityTag = Regex("(?:W/)?\"[ !#-~]{1,254}\"")

    private fun opaqueTag(value: String) = value.removePrefix("W/")

    fun validETag(value: String): Boolean = entityTag.matches(value)

    /** Throws [SchoolEventsError.InvalidResponse] for a 304 that does not belong to the saved result. */
    fun isNotModified(
        status: Int, data: ByteArray, sentETag: String?, receivedETag: String?, hasSavedResult: Boolean,
    ): Boolean {
        if (status != 304) return false
        if (data.isNotEmpty() || !hasSavedResult || sentETag == null || !validETag(sentETag) ||
            receivedETag == null || !validETag(receivedETag) || opaqueTag(sentETag) != opaqueTag(receivedETag)
        ) throw SchoolEventsError.InvalidResponse()
        return true
    }
}
