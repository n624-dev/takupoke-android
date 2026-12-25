package jp.n624.takupoke.core.notifications

import java.util.UUID
import jp.n624.takupoke.core.common.DocumentStore
import jp.n624.takupoke.core.common.storageJson
import jp.n624.takupoke.core.common.write
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/**
 * The saved comparison baseline. It is derived from school documents, so [store] must be one that the
 * half-year retention clears. A damaged value is kept beside it before a new baseline replaces it.
 */
class NotificationBaselineStore(private val store: DocumentStore) {
    class ReadError(val code: Code) : Exception(code.name) {
        @Suppress("EnumEntryName")
        enum class Code { malformedJSON, invalidStructure, unsupportedFormat }
    }

    fun load(): ScheduleNotificationSnapshot {
        val bytes = store.read(KEY) ?: return ScheduleNotificationSnapshot()
        return try {
            decode(bytes)
        } catch (error: ReadError) {
            if (error.code != ReadError.Code.malformedJSON) throw error
            ScheduleNotificationSnapshot().also { replace(bytes, it, MALFORMED) }
        }
    }

    /** Replaces a value of the known format whose structure is damaged. */
    fun restoreKnownStructure(baseline: ScheduleNotificationSnapshot) {
        val bytes = store.read(KEY)
        if (baseline.pending.isNotEmpty() || bytes == null) throw ReadError(ReadError.Code.invalidStructure)
        try {
            decode(bytes)
        } catch (error: ReadError) {
            if (error.code != ReadError.Code.invalidStructure) throw error
            return replace(bytes, baseline, INVALID)
        }
        error("The saved notification baseline is readable")
    }

    fun save(snapshot: ScheduleNotificationSnapshot) =
        store.write(KEY, ScheduleNotificationSnapshot.serializer(), snapshot)

    private fun replace(bytes: ByteArray, baseline: ScheduleNotificationSnapshot, archivePrefix: String) = store.transaction {
        store.write(archivePrefix + UUID.randomUUID(), bytes)
        save(baseline)
    }

    private fun decode(bytes: ByteArray): ScheduleNotificationSnapshot {
        val json = try {
            storageJson.parseToJsonElement(bytes.decodeToString())
        } catch (_: SerializationException) {
            throw ReadError(ReadError.Code.malformedJSON)
        }
        val fields = json as? JsonObject ?: throw ReadError(ReadError.Code.unsupportedFormat)
        val supported = if ("formatVersion" in fields) {
            (fields["formatVersion"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ==
                ScheduleNotificationSnapshot.CURRENT_FORMAT
        } else unversionedKeys.containsAll(fields.keys)
        if (!supported) throw ReadError(ReadError.Code.unsupportedFormat)
        return try {
            storageJson.decodeFromJsonElement(ScheduleNotificationSnapshot.serializer(), json)
        } catch (_: IllegalArgumentException) {
            throw ReadError(ReadError.Code.invalidStructure)
        }
    }

    companion object {
        const val KEY = "notifications/baseline"
        const val MALFORMED = "notifications/baseline-malformed-"
        const val INVALID = "notifications/baseline-invalid-"
        private val unversionedKeys = setOf("changeDocument", "changes", "changeVisibility", "specialDigests", "pending")
    }
}
