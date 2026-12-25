package jp.n624.takupoke.android.shell

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.File
import jp.n624.takupoke.android.testing.TestData
import jp.n624.takupoke.core.common.MemoryDocumentStore
import jp.n624.takupoke.core.common.SchoolDataPeriod
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The database of version 0.1.1 with made-up values. */
class LegacyDataTest {
    private val times = """{"schemaVersion":1,"days":[]}"""
    private val revision = "A".repeat(43)

    private fun File.fill(period: String) = SQLiteDatabase.openOrCreateDatabase(this, null).use { database ->
        database.execSQL("CREATE TABLE material(kind TEXT PRIMARY KEY, record TEXT NOT NULL)")
        database.execSQL("CREATE TABLE value_store(key TEXT PRIMARY KEY, value TEXT NOT NULL)")
        val values = mapOf(
            "period" to period, "times" to times, "revision:timetable-times-revision" to revision,
            "fetched:times" to "1000", "events:2026" to "{}",
        )
        values.forEach { (key, value) -> database.execSQL("INSERT INTO value_store VALUES(?, ?)", arrayOf(key, value)) }
        database.execSQL(
            "INSERT INTO material VALUES(?, ?)",
            arrayOf("TIMETABLE", """{"kind":"TIMETABLE","uri":"content://example/document/1","name":"架空.pdf"}"""),
        )
    }

    private fun keys(file: File) = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { database ->
        database.rawQuery("SELECT key FROM value_store ORDER BY key", null).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
        }
    }

    private fun withOldData(period: SchoolDataPeriod, test: (Context, File) -> Unit) = TestData().use { data ->
        val file = File(data.context.noBackupFilesDir, "takupoke.sqlite")
        file.fill("${period.schoolYear}-${period.half}")
        test(data.context, file)
    }

    @Test fun currentDataIsMovedAndEventsStay() {
        val period = SchoolDataPeriod(2026, 2)
        withOldData(period) { context, file ->
            val legacy = LegacyData(context)
            assertFalse(legacy.discardUnless(period))
            val store = MemoryDocumentStore()
            legacy.importAccountData(store)
            assertNotNull(store.read("times/saved"))
            assertEquals(setOf("content://example/document/1"), legacy.documentAddresses())
            assertEquals(listOf("events:2026", "period"), keys(file))
        }
    }

    @Test fun dataOfAnEarlierHalfYearIsDeleted() = withOldData(SchoolDataPeriod(2026, 1)) { context, file ->
        val legacy = LegacyData(context)
        assertTrue(legacy.discardUnless(SchoolDataPeriod(2026, 2)))
        val store = MemoryDocumentStore()
        legacy.importAccountData(store)
        assertTrue(store.keys("").isEmpty())
        assertTrue(legacy.documentAddresses().isEmpty())
        assertEquals(listOf("events:2026"), keys(file))
    }
}
