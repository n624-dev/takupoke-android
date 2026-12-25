package jp.n624.takupoke.android.events

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import java.io.File
import jp.n624.takupoke.core.events.LegacySchoolEvents

/**
 * The events of version 0.1.1, read from its database without changing it. An unreadable database only means
 * that nothing is taken over; it is tried again at the next start.
 */
fun legacySchoolEvents(context: Context): LegacySchoolEvents {
    val file = File(context.noBackupFilesDir, "takupoke.sqlite")
    return LegacySchoolEvents { if (file.isFile) eventRows(file) else emptyMap() }
}

private fun eventRows(file: File): Map<String, String> = try {
    SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { database ->
        database.rawQuery("SELECT key, value FROM value_store WHERE key LIKE 'events%'", null).use { cursor ->
            buildMap { while (cursor.moveToNext()) put(cursor.getString(0), cursor.getString(1)) }
        }
    }
} catch (_: SQLiteException) {
    emptyMap()
}
