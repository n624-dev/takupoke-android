package jp.n624.takupoke.android.shell

import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import java.io.File
import jp.n624.takupoke.android.testing.TestData
import jp.n624.takupoke.android.testing.TestFile
import jp.n624.takupoke.core.common.MemoryDocumentStore
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.common.SchoolDataRetention
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Source
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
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

    @Test fun retryAfterDeletingTheRowsStillDeletesExpiredCopies() = withOldData(SchoolDataPeriod(2032, 1)) { context, file ->
        val copy = File(context.noBackupFilesDir, "school/materials/example.pdf")
        copy.parentFile!!.mkdirs()
        copy.writeText("synthetic")
        assertFalse(LegacyData(context).discardUnless(SchoolDataPeriod(2032, 1)))
        assertTrue(copy.exists())
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { database ->
            database.delete("material", null, null)
            database.delete("value_store", "key NOT LIKE 'events%'", null)
        }
        assertFalse(LegacyData(context).discardUnless(SchoolDataPeriod(2032, 2)))
        assertFalse(copy.parentFile!!.exists())
        assertEquals(listOf("events:2026"), keys(file))
    }

    @Test fun damagedRowsNeedReselectionAndKeepTheOtherGrants() = withOldData(SchoolDataPeriod(2032, 1)) { context, file ->
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { database ->
            val broken = mapOf("CHANGES" to "{", "EXAM" to """{"uri":{}}""", "RETURN" to """{"uri":"file:///invalid"}""")
            broken.forEach { (kind, record) -> database.execSQL("INSERT INTO material VALUES(?, ?)", arrayOf(kind, record)) }
        }
        val store = MemoryDocumentStore()
        repeat(2) {
            val legacy = LegacyData(context)
            assertFalse(legacy.discardUnless(SchoolDataPeriod(2032, 1)))
            assertEquals(setOf("content://example/document/1"), legacy.documentAddresses())
            legacy.importAccountData(store)
            assertNotNull(store.read("times/saved"))
            assertEquals(setOf("content://example/document/1"), legacy.documentAddresses())
            assertFalse(legacy.needsReselection(Source.timetable))
            assertTrue(legacy.needsReselection(Source.changes))
            assertTrue(legacy.needsReselection(Source.exam))
            assertTrue(legacy.needsReselection(Source.examReturn))
        }
    }

    @Test fun backgroundCleanupReleasesExpiredGrantsEvenWhenChecksArePaused() {
        val first = TestData()
        val current = SchoolDataPeriod.current()
        SchoolDataRetention(first.context.noBackupFilesDir).replace(SchoolDataPeriod(current.schoolYear - 1, 1))
        val document = TestFile("expired.pdf", "%PDF-1.4".encodeToByteArray())
        val resolver = first.context.contentResolver
        resolver.takePersistableUriPermission(document.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        assertTrue(resolver.persistedUriPermissions.any { it.uri == document.uri && it.isReadPermission })
        runBlocking(Dispatchers.Main) {
            first.data.materials.pauseAutomaticChecks()
            first.data.specialSchedules.pauseAutomaticChecks()
        }
        first.relaunched().use { test ->
            runBlocking(Dispatchers.Main) { test.data.refreshInBackground() }
            assertEquals(current, SchoolDataRetention(test.context.noBackupFilesDir).installedPeriod())
            assertFalse(resolver.persistedUriPermissions.any { it.uri == document.uri && it.isReadPermission })
            assertTrue(test.data.materials.state.value.operation.automaticChecksSuspended)
            assertTrue(test.data.specialSchedules.state.value.operation.automaticChecksSuspended)
        }
    }
}
