package jp.n624.takupoke.core.events

import jp.n624.takupoke.core.l10n.tr
import kotlinx.serialization.json.JsonObject
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NotDirectoryException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.time.Instant
import java.time.LocalDate

/**
 * Annual coverage comes from validated saved payloads, not from whether a day has an event or whether the
 * combined analysis contains a different school year's data.
 */
data class SchoolEventsCoverage(val savedYears: Set<Int>) {
    fun contains(day: LocalDate): Boolean = (if (day.monthValue >= 4) day.year else day.year - 1) in savedYears

    fun coversWeek(starting: LocalDate): Boolean = (0L..6L).all { contains(starting.plusDays(it)) }
}

data class SchoolEventsAvailableLoad(val saved: Map<Int, SavedSchoolEvents>, val failedYears: Set<Int>) {
    val warning: String? get() = warning(failedYears)

    companion object {
        fun warning(years: Set<Int>): String? {
            if (years.isEmpty()) return null
            return tr(
                "%@年度の保存済み学校行事を読み取れません。正常な年度の結果は表示しています。該当年度を再取得してください。端末内の結果は削除していません。",
                years.sorted().joinToString(tr("、")),
            )
        }
    }
}

/**
 * One file per school year in [root], replaced atomically. [check] throws when the caller was cancelled.
 * The owner of the folder must keep it out of backups.
 */
class SchoolEventsStore(private val root: Path, private val check: () -> Unit = {}) {
    init {
        Files.createDirectories(root)
    }

    fun loadAll(): Map<Int, SavedSchoolEvents> {
        val available = loadAvailable()
        if (available.failedYears.isNotEmpty()) throw SchoolEventsError.InvalidResponse()
        return available.saved
    }

    /**
     * Only confirmed content or type failures are isolated by year. A directory, permission or
     * cancellation error still fails the whole load.
     */
    fun loadAvailable(): SchoolEventsAvailableLoad {
        check()
        if (!Files.isDirectory(root)) throw NotDirectoryException(root.toString())
        val files = Files.newDirectoryStream(root).use { it.toList() }
        val saved = sortedMapOf<Int, SavedSchoolEvents>()
        val failedYears = sortedSetOf<Int>()
        for (file in files) {
            check()
            val year = eventsFile.matchEntire(file.fileName.toString())?.groupValues?.get(1)?.toInt() ?: continue
            if (year !in 1900..9998) continue
            try {
                saved[year] = read(file, year)
            } catch (_: SchoolEventsError.InvalidResponse) {
                failedYears.add(year)
            }
        }
        check()
        return SchoolEventsAvailableLoad(saved, failedYears)
    }

    private fun read(file: Path, year: Int): SavedSchoolEvents {
        val value = decode(boundedBytes(file, maximumSavedBytes)) { SavedSchoolEvents.fromJson(it) }
        val verified = SchoolEventsPayload.decode(value.payload.encoded(), year)
        return value.copy(
            payload = verified,
            apiETag = value.apiETag?.takeIf(SchoolEventsResponse::validETag),
            responseDataVersion = value.responseDataVersion?.takeIf { SchoolEventsSourceStatus.isDataVersion(it) },
        )
    }

    fun save(
        payload: SchoolEventsPayload, apiETag: String? = null, fetchedAt: Instant? = Instant.now(),
        responseDataVersion: String? = null, lastEventsCheckedAt: Instant? = null,
    ) = save(SavedSchoolEvents(fetchedAt, payload, apiETag, responseDataVersion, lastEventsCheckedAt))

    fun save(value: SavedSchoolEvents) {
        val checked = SchoolEventsPayload.decode(value.payload.encoded(), value.payload.schoolYear)
        if (value.apiETag != null && !SchoolEventsResponse.validETag(value.apiETag) ||
            value.responseDataVersion != null && !SchoolEventsSourceStatus.isDataVersion(value.responseDataVersion)
        ) throw SchoolEventsError.InvalidResponse()
        write(EventsJson.encode(value.toJson()), "events-${checked.schoolYear}.json", maximumSavedBytes)
    }

    /** Versions 0.2.0 to 0.2.5 saved the check time of a legacy row as its missing update time. */
    internal fun forgetUpdate(year: Int, copied: Instant) {
        try {
            val value = read(root.resolve("events-$year.json"), year)
            if (value.fetchedAt == copied) save(value.copy(fetchedAt = null))
        } catch (_: SchoolEventsError.InvalidResponse) {
            // Loading reports a damaged year.
        } catch (_: IOException) {
            // Tried again at the next start; the events themselves stay usable.
        }
    }

    fun hasEvents(year: Int): Boolean = Files.exists(root.resolve("events-$year.json"), LinkOption.NOFOLLOW_LINKS)

    /**
     * Advisory files are separate from events-*.json. Damage here must never prevent loading healthy
     * annual events.
     */
    fun loadSourceStatus(year: Int): SavedSchoolEventsSourceStatus? {
        if (year !in 1900..9998) throw SchoolEventsError.InvalidResponse()
        val file = root.resolve("source-status-$year.json")
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return null
        val value = decode(boundedBytes(file, maximumStatusBytes)) { SavedSchoolEventsSourceStatus.fromJson(it) }
        if (!value.isValid(year)) throw SchoolEventsError.InvalidResponse()
        return value
    }

    fun saveSourceStatus(value: SavedSchoolEventsSourceStatus) {
        val year = value.response.schoolYear
        if (!value.isValid(year)) throw SchoolEventsError.InvalidResponse()
        write(EventsJson.encode(value.toJson()), "source-status-$year.json", maximumStatusBytes)
    }

    fun loadRefreshState(year: Int): SchoolEventsRefreshState? {
        val file = root.resolve("refresh-$year.json")
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return null
        val state = decode(boundedBytes(file, maximumStateBytes)) { SchoolEventsRefreshState.fromJson(it) }
        if (!state.isValid(year)) throw SchoolEventsError.InvalidResponse()
        return state
    }

    fun saveRefreshState(value: SchoolEventsRefreshState) {
        if (!value.isValid(value.target.year)) throw SchoolEventsError.InvalidResponse()
        write(EventsJson.encode(value.toJson()), "refresh-${value.target.year}.json", maximumStateBytes)
    }

    private fun boundedBytes(file: Path, maximum: Int): ByteArray {
        val info = Files.readAttributes(file, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (!info.isRegularFile || info.size() > maximum) throw SchoolEventsError.InvalidResponse()
        val data = Files.readAllBytes(file)
        check()
        if (data.size > maximum) throw SchoolEventsError.InvalidResponse()
        return data
    }

    private fun <T> decode(data: ByteArray, read: (JsonObject) -> T): T = try {
        read(EventsJson.parse(data))
    } catch (_: EventsJson.Malformed) {
        throw SchoolEventsError.InvalidResponse()
    }

    private fun write(data: ByteArray, name: String, maximum: Int) {
        if (data.size > maximum) throw SchoolEventsError.InvalidResponse()
        check()
        val target = root.resolve(name)
        // A rename could replace an empty directory; only a file or a link is ever ours to replace.
        if (Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) throw IOException("Not a file: $name")
        val temporary = Files.createTempFile(root, ".write-", ".tmp")
        try {
            FileChannel.open(temporary, StandardOpenOption.WRITE).use { channel ->
                val buffer = ByteBuffer.wrap(data)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    data class Snapshot(
        val store: SchoolEventsStore,
        val available: SchoolEventsAvailableLoad,
        val statuses: Map<Int, SavedSchoolEventsSourceStatus>,
        val errors: Map<Int, String>,
        val states: Map<Int, SchoolEventsRefreshState>,
    )

    companion object {
        /** The API bounds the payload alone to 1 MB. The saved file also has times and a bounded, escaped ETag. */
        private const val maximumSavedBytes = SchoolEventsPayload.maximumBytes + 2_048
        private const val maximumStatusBytes = 18_432
        private const val maximumStateBytes = 4_096
        const val directoryName = "SchoolEventsAPI"

        private val eventsFile = Regex("events-([0-9]{4})\\.json")

        /** Reads everything saved below [storeRoot]. [legacy] supplies the results of Android 0.1.1. */
        fun read(
            storeRoot: Path, preferredFormat: SchoolEventsFormat, legacy: LegacySchoolEvents? = null,
        ): Snapshot {
            val store = SchoolEventsStore(storeRoot.resolve(directoryName))
            legacy?.importInto(store)
            val available = store.loadAvailable()
            val statuses = mutableMapOf<Int, SavedSchoolEventsSourceStatus>()
            val errors = mutableMapOf<Int, String>()
            val states = available.saved.mapValues { (year, current) ->
                try {
                    store.loadSourceStatus(year)?.let { statuses[year] = it }
                } catch (_: SchoolEventsError) {
                    errors[year] = unreadableStatus()
                } catch (_: IOException) {
                    errors[year] = unreadableStatus()
                }
                val target = SchoolEventsSourceTarget(current)
                store.refreshStateOrNull(year)?.takeIf { it.target == target && it.requestedBodyFormat == preferredFormat }
                    ?: SchoolEventsRefreshState(target, preferredFormat)
            }
            return Snapshot(store, available, statuses, errors, states)
        }

        private fun unreadableStatus() = tr("保存済みの元PDF確認結果を読み取れません。学校行事は表示しています。")

        private fun SchoolEventsStore.refreshStateOrNull(year: Int): SchoolEventsRefreshState? = try {
            loadRefreshState(year)
        } catch (_: SchoolEventsError) {
            null
        } catch (_: IOException) {
            null
        }
    }
}

/**
 * The events that Android 0.1.1 kept as key and value rows: `events:<year>` (v1 JSON), `events-etag:<year>`,
 * `events-fetched:<year>` and `events-checked:<year>` (epoch milliseconds). The rows are only read.
 */
class LegacySchoolEvents(private val rows: () -> Map<String, String>) {
    /**
     * Years that already have a new file keep it, except for an update time that was never known; an unusable
     * old row is skipped, not repaired.
     */
    internal fun importInto(store: SchoolEventsStore) {
        val values = rows()
        for ((key, body) in values) {
            val year = key.takeIf { it.startsWith("events:") }?.removePrefix("events:")?.toIntOrNull() ?: continue
            if (year !in 1900..9998) continue
            val checked = time(values["events-checked:$year"])
            val fetched = time(values["events-fetched:$year"])
            if (store.hasEvents(year)) {
                if (fetched == null && checked != null) store.forgetUpdate(year, checked)
                continue
            }
            val payload = try {
                SchoolEventsPayload.decode(body.encodeToByteArray(), year, SchoolEventsFormat.v1)
            } catch (_: SchoolEventsError.InvalidResponse) {
                continue
            }
            store.save(
                payload,
                apiETag = values["events-etag:$year"]?.takeIf(SchoolEventsResponse::validETag),
                fetchedAt = fetched,
                lastEventsCheckedAt = checked,
            )
        }
    }

    private fun time(value: String?): Instant? = value?.toLongOrNull()?.takeIf { it > 0 }?.let(Instant::ofEpochMilli)
}
