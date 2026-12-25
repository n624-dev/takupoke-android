package jp.n624.takupoke.android.shell

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File
import jp.n624.takupoke.core.common.DocumentStore

/**
 * Transactional storage outside backups. [school] is erased when the retention period changes in April and
 * October; [personal] holds public data and the user's own data (events, countdowns) and is kept.
 * Large files (PDF, XLSX) belong in the directories of `SchoolDataRetention`, not here.
 */
class SchoolDatabase internal constructor(context: Context, file: File) {
    constructor(context: Context) : this(context, File(context.noBackupFilesDir, "documents.sqlite"))

    private val helper = object : SQLiteOpenHelper(context, file.path, null, 1) {
        override fun onConfigure(db: SQLiteDatabase) {
            db.execSQL("PRAGMA synchronous = FULL")
        }

        override fun onCreate(db: SQLiteDatabase) = db.execSQL(
            "CREATE TABLE document(scope TEXT NOT NULL, key TEXT NOT NULL, value BLOB NOT NULL, PRIMARY KEY(scope, key))",
        )

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) =
            error("Unsupported database version $oldVersion")
    }

    val school: DocumentStore = Store("school")
    val personal: DocumentStore = Store("personal")

    /** Part of the retention change; throws when the data could not be erased. */
    fun eraseSchoolData() {
        helper.writableDatabase.delete("document", "scope = ?", arrayOf("school"))
    }

    fun close() = helper.close()

    private inner class Store(private val scope: String) : DocumentStore {
        // A row is limited by the cursor window (about 2 MB), so values are read in parts.
        override fun read(key: String): ByteArray? = transaction {
            val length = helper.writableDatabase.rawQuery(
                "SELECT length(value) FROM document WHERE scope = ? AND key = ?", arrayOf(scope, key),
            ).use { if (it.moveToFirst()) it.getInt(0) else null } ?: return@transaction null
            val result = ByteArray(length)
            for (offset in 0 until length step PART) {
                helper.writableDatabase.rawQuery(
                    "SELECT substr(value, ${offset + 1}, $PART) FROM document WHERE scope = ? AND key = ?", arrayOf(scope, key),
                ).use {
                    check(it.moveToFirst())
                    it.getBlob(0).copyInto(result, offset)
                }
            }
            result
        }

        override fun write(key: String, value: ByteArray) =
            helper.writableDatabase.execSQL("INSERT OR REPLACE INTO document VALUES(?, ?, ?)", arrayOf<Any>(scope, key, value))

        override fun remove(key: String) {
            helper.writableDatabase.delete("document", "scope = ? AND key = ?", arrayOf(scope, key))
        }

        override fun keys(prefix: String): List<String> = helper.writableDatabase.rawQuery(
            "SELECT key FROM document WHERE scope = ? AND substr(key, 1, ?) = ? ORDER BY key",
            arrayOf(scope, prefix.codePointCount(0, prefix.length).toString(), prefix),
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } }

        override fun <T> transaction(block: () -> T): T {
            val database = helper.writableDatabase
            database.beginTransaction()
            try {
                val result = block()
                database.setTransactionSuccessful()
                return result
            } finally {
                database.endTransaction()
            }
        }
    }

    private companion object {
        const val PART = 512 * 1024
    }
}
