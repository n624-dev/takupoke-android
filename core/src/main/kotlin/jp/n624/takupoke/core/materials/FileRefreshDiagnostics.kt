package jp.n624.takupoke.core.materials

import java.util.UUID
import jp.n624.takupoke.core.common.storageJson
import jp.n624.takupoke.core.special.SpecialScheduleKind
import kotlinx.serialization.Serializable

internal fun uptimeSeconds(): Double = System.nanoTime() / 1e9

/** Only fixed event codes and elapsed times; no addresses, names or hashes. */
class FileRefreshDiagnostics(limit: Int = 512, private val now: () -> Double = ::uptimeSeconds) {
    /** One of the four files the user selects. */
    @Suppress("EnumEntryName")
    @Serializable
    enum class Source {
        timetable, changes, exam, examReturn;

        val rawValue: String get() = name
        val title: String
            get() = when (this) {
                timetable -> MaterialKind.timetable.title
                changes -> MaterialKind.changes.title
                exam -> SpecialScheduleKind.exam.title
                examReturn -> SpecialScheduleKind.examReturn.title
            }
    }

    @Suppress("EnumEntryName")
    @Serializable
    enum class Step {
        foreground, background, observationStart, observationStop,
        registrationComplete, registrationFailure, registrationTimedOut, initialRefresh,
        providerChange, providerMove, providerDelete,
        metadataUnavailable, metadataChanged, metadataUnchanged,
        coordinatorMatched, coordinatorUnmatched, scheduled, delivered,
        refreshStarted, hashSame, hashChanged, refreshFailed, cancelled,
        readVersionRecorded, readVersionUnavailable,
        pipelineStage, pipelineFinished,
    }

    @Serializable
    data class Entry(
        val sequence: Int,
        val elapsedMilliseconds: Int,
        val step: Step,
        val source: Source? = null,
        val operationID: String? = null,
        val reason: FilePipeline.Reason? = null,
        val stage: FilePipeline.Stage? = null,
        val attempt: Int? = null,
    )

    @Serializable
    data class Snapshot(val schemaVersion: Int, val totalEntries: Int, val omittedEntries: Int, val entries: List<Entry>)

    private val limit = limit.coerceIn(2, 512)
    private val started = now()
    private var total = 0
    private val entries = mutableListOf<Entry>()

    @Synchronized
    fun record(
        step: Step,
        source: Source? = null,
        operationID: UUID? = null,
        reason: FilePipeline.Reason? = null,
        stage: FilePipeline.Stage? = null,
        attempt: Int? = null,
    ) {
        total += 1
        val elapsed = (maxOf(0.0, now() - started) * 1000).toInt()
        // Keep the initial registration and the latest feedback cycle.
        if (entries.size == limit) entries.removeAt(minOf(32, limit / 2))
        entries += Entry(total, elapsed, step, source, operationID?.toString(), reason, stage, attempt)
    }

    @Synchronized
    fun clear() {
        total = 0
        entries.clear()
    }

    val snapshot: Snapshot
        @Synchronized get() = Snapshot(1, total, total - entries.size, entries.toList())

    val report: String get() = "TAKUPOKE-REFRESH-TRACE-1\n" + storageJson.encodeToString(Snapshot.serializer(), snapshot)
}
