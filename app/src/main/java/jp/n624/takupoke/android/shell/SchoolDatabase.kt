package jp.n624.takupoke.android.shell

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File
import java.nio.file.Files
import jp.n624.takupoke.core.common.DocumentStore

/**
 * Transactional storage outside backups. [school] is erased by `SchoolDataRetention` in April and
 * October (its directory is one of the private paths); [personal] is kept.
 */
class SchoolDatabase(context: Context, root: File = context.noBackupFilesDir) {
    private val schoolStore = SQLiteDocumentStore(context, File(root, "SchoolDocuments/documents.sqlite"))
    private val personalStore = SQLiteDocumentStore(context, File(root, "personal.sqlite"))

    val school: DocumentStore get() = schoolStore
    val personal: DocumentStore get() = personalStore

    /** Before the school directory is moved or deleted. The next access opens a new database. */
    fun closeSchool() = schoolStore.close()

    fun close() {
        schoolStore.close()
        personalStore.close()
    }
}

private class SQLiteDocumentStore(private val context: Context, private val file: File) : DocumentStore {
    private var helper: SQLiteOpenHelper? = null

    /** Only used by the thread that holds the transaction. */
    private var nestedFailure = false

    private val database: SQLiteDatabase
        get() = synchronized(this) {
            val current = helper ?: run {
                Files.createDirectories(file.parentFile!!.toPath())
                Helper(context, file).also { helper = it }
            }
            current.writableDatabase
        }

    fun close() = synchronized(this) {
        helper?.close()
        helper = null
    }

    // A row is limited by the cursor window (about 2 MB), so values are read in parts.
    override fun read(key: String): ByteArray? = transaction {
        val length = database.rawQuery("SELECT length(value) FROM document WHERE key = ?", arrayOf(key))
            .use { if (it.moveToFirst()) it.getInt(0) else null } ?: return@transaction null
        val result = ByteArray(length)
        for (offset in 0 until length step PART) {
            database.rawQuery("SELECT substr(value, ${offset + 1}, $PART) FROM document WHERE key = ?", arrayOf(key)).use {
                check(it.moveToFirst())
                it.getBlob(0).copyInto(result, offset)
            }
        }
        result
    }

    override fun write(key: String, value: ByteArray) =
        database.execSQL("INSERT OR REPLACE INTO document VALUES(?, ?)", arrayOf<Any>(key, value))

    override fun remove(key: String) {
        database.delete("document", "key = ?", arrayOf(key))
    }

    override fun keys(prefix: String): List<String> =
        database.rawQuery("SELECT key FROM document ORDER BY key", null).use { cursor ->
            buildList { while (cursor.moveToNext()) cursor.getString(0).takeIf { it.startsWith(prefix) }?.let(::add) }
        }

    override fun <T> transaction(block: () -> T): T {
        val current = database
        val outermost = !current.inTransaction()
        current.beginTransaction()
        if (outermost) nestedFailure = false
        try {
            val result = block()
            // SQLite would drop everything without an error when an inner block had failed.
            check(!nestedFailure) { "A nested transaction failed" }
            current.setTransactionSuccessful()
            return result
        } catch (error: Throwable) {
            nestedFailure = true
            throw error
        } finally {
            current.endTransaction()
        }
    }

    private class Helper(context: Context, file: File) : SQLiteOpenHelper(context, file.path, null, 1) {
        override fun onConfigure(db: SQLiteDatabase) = db.execSQL("PRAGMA synchronous = FULL")
        override fun onCreate(db: SQLiteDatabase) =
            db.execSQL("CREATE TABLE document(key TEXT PRIMARY KEY NOT NULL, value BLOB NOT NULL)")
        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) =
            error("Unsupported database version $oldVersion")
    }

    private companion object {
        const val PART = 512 * 1024
    }
}
