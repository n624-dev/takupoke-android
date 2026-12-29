package jp.n624.takupoke.android.shell

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.util.Log
import java.io.File
import java.io.IOException
import jp.n624.takupoke.core.common.DocumentStore
import jp.n624.takupoke.core.common.LegacyAccountData
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Source
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.materials.MaterialsModel
import jp.n624.takupoke.core.materials.SpecialSchedulesModel
import jp.n624.takupoke.core.materials.source
import jp.n624.takupoke.core.special.SpecialScheduleKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The school data of version 0.1.1 (`takupoke.sqlite` and `school/materials`). A value is deleted there only
 * after the new models have saved it, so an interrupted import continues at the next start. The events rows are
 * read by the events model itself and stay.
 */
class LegacyData(context: Context) {
    private val file = File(context.noBackupFilesDir, "takupoke.sqlite")
    private val copies = File(context.noBackupFilesDir, "school/materials")

    /** Addresses of the selected documents by their old kind, as far as they are not taken over. */
    @Volatile private var documents: Map<String, String?> = emptyMap()
    private val requested = mutableSetOf<String>()

    fun documentAddresses(): Set<String> = documents.values.filterNotNull().toSet()

    fun needsReselection(source: Source): Boolean = documents.any { (kind, address) ->
        address == null && (regularKinds[kind]?.source == source || specialKinds[kind]?.source == source)
    }

    /** Deletes the data unless it belongs to [period]. True when there was any. Blocks. */
    fun discardUnless(period: SchoolDataPeriod?): Boolean {
        documents = emptyMap()
        var found = false
        val keep = open { database ->
            val stored = database.values("SELECT value FROM value_store WHERE key = 'period'").firstOrNull()
            if (period != null && stored == "${period.schoolYear}-${period.half}") {
                documents = database.documents()
                return@open true
            }
            found = database.values("SELECT kind FROM material").isNotEmpty() ||
                database.values("SELECT key FROM value_store WHERE key IN ('links', 'mapping', 'times')").isNotEmpty()
            database.beginTransaction()
            try {
                database.delete("material", null, null)
                database.delete("value_store", "key NOT LIKE 'events%'", null)
                database.setTransactionSuccessful()
            } finally {
                database.endTransaction()
            }
            false
        }
        if (keep != true) deleteCopies()
        return found
    }

    /** Moves links and lesson times to [store] and reads which documents were selected. Blocks. */
    fun importAccountData(store: DocumentStore) {
        open { database ->
            val rows = database.rows("SELECT key, value FROM value_store WHERE key NOT LIKE 'events%'")
            if ("mapping" in rows || LegacyAccountData.entries.any { it.key in rows }) {
                for (data in LegacyAccountData.entries) data.import(rows, store)
                database.delete("value_store", "key NOT LIKE 'events%' AND key != 'period'", null)
            }
            documents = database.documents()
        }
    }

    /** Keep damaged rows and their copies until the user replaces them or the period ends. */
    private fun SQLiteDatabase.documents(): Map<String, String?> =
        rows("SELECT kind, record FROM material").mapValues { (_, record) ->
            val value = try {
                Json.parseToJsonElement(record) as? JsonObject
            } catch (_: IllegalArgumentException) {
                null
            }
            val uri = value?.get("uri") as? JsonPrimitive
            uri?.takeIf { it.isString }?.content?.takeIf { address ->
                val parsed = Uri.parse(address)
                val authority = parsed.authority
                parsed.scheme == "content" && !authority.isNullOrBlank() && authority.none { it.isWhitespace() } &&
                    address.none { it.isISOControl() }
            }
        }

    /** Selects the old documents again. Call it on the main thread whenever a model changed. */
    fun importDocuments(materials: MaterialsModel, specials: SpecialSchedulesModel, scope: CoroutineScope) {
        val pending = documents
        if (pending.isEmpty()) return
        val saved = mutableSetOf<String>()
        val regular = materials.state.value
        val special = specials.state.value
        for ((old, address) in pending) {
            val material = regularKinds[old]
            val schedule = specialKinds[old]
            when {
                material == null && schedule == null -> saved += old
                material != null && regular.ready ->
                    if (regular.record(material) != null) saved += old
                    else if (address != null && requested.add(old)) materials.restoreSelection(material, address)
                schedule != null && special.ready ->
                    if (schedule in special.sources) saved += old
                    else if (address != null && requested.add(old)) specials.restoreSelection(schedule, address)
            }
        }
        if (saved.isEmpty()) return
        documents = pending - saved
        val finished = documents.isEmpty()
        scope.launch(Dispatchers.IO) {
            try {
                open { database -> saved.forEach { database.delete("material", "kind = ?", arrayOf(it)) } }
                if (finished) deleteCopies()
            } catch (error: Exception) {
                Log.w("LegacyData", "Could not delete the imported data", error) // Repeated at the next start.
            }
        }
    }

    private fun deleteCopies() {
        if (copies.exists() && !copies.deleteRecursively()) throw IOException("Could not delete the old files")
    }

    /** Null without a database of the old version. */
    private fun <T> open(block: (SQLiteDatabase) -> T): T? {
        if (!file.isFile) return null
        return SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use(block)
    }

    private fun SQLiteDatabase.values(query: String): List<String> = rawQuery(query, null).use { cursor ->
        buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
    }

    private fun SQLiteDatabase.rows(query: String): Map<String, String> = rawQuery(query, null).use { cursor ->
        buildMap { while (cursor.moveToNext()) put(cursor.getString(0), cursor.getString(1)) }
    }

    private companion object {
        val regularKinds = mapOf("TIMETABLE" to MaterialKind.timetable, "CHANGES" to MaterialKind.changes)
        val specialKinds = mapOf("EXAM" to SpecialScheduleKind.exam, "RETURN" to SpecialScheduleKind.examReturn)
    }
}
