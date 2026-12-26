package jp.n624.takupoke.core.countdown

import java.io.IOException
import java.util.UUID
import jp.n624.takupoke.core.common.DocumentStore
import jp.n624.takupoke.core.common.MemoryDocumentStore
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.common.storageJson
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CountdownStoreTest {
    private val documents = MemoryDocumentStore()
    private val schoolData = MemoryDocumentStore()
    private val store = CountdownStore(documents, schoolData)
    private val scope = "a".repeat(64)

    private fun personal(title: String, first: String, last: String = first) =
        CountdownRegistration(UUID.randomUUID(), CountdownRegistration.Target.Personal(dates(title, first, last)))

    private fun readKind(block: () -> Unit) = assertFailsWith<CountdownStore.ReadError> { block() }.kind

    @Test fun `registrations reject invalid writes and survive the school data period`() {
        val target = CountdownRegistration.Target.School(
            CountdownEventReference(2032, "stable-1"), dates("架空の学校行事", "2032-10-01"), "自分用",
        )
        val library = CountdownLibrary(
            registrations = listOf(
                CountdownRegistration(UUID.randomUUID(), target), personal("自分の入力", "2032-03-31", "2032-04-02"),
            ),
            automatic = CountdownAutomatic(enabled = true, mode = CountdownExamMode.selectedClass),
        )
        store.save(library)
        assertEquals(library, store.load())
        val duplicate = library.copy(registrations = library.registrations + CountdownRegistration(UUID.randomUUID(), target))
        assertFailsWith<IllegalArgumentException> { store.save(duplicate) }
        schoolData.removeAll("")
        assertEquals(library, store.load())
    }

    @Test fun `recovery preserves the damaged bytes and installs a writable library`() {
        assertEquals(CountdownLibrary(), store.load())
        val registration = personal("架空の予定", "2032-04-01")
        store.save(CountdownLibrary(registrations = listOf(registration)))
        for (damaged in listOf("{", "{}", """{"version":2}""")) {
            val corrupt = damaged.encodeToByteArray()
            documents.removeAll(CountdownStore.RECOVERY)
            documents.write(CountdownStore.LIBRARY, corrupt)
            assertEquals(CountdownStore.ReadError.Kind.corrupt, readKind { store.load() })
            assertContentEquals(corrupt, documents.read(CountdownStore.LIBRARY))
            store.preserveCorruptFileAndReset()
            assertEquals(CountdownLibrary(), store.load())
            assertContentEquals(corrupt, documents.read(documents.keys(CountdownStore.RECOVERY).single()))
        }
        store.save(CountdownLibrary(registrations = listOf(registration)))
        assertEquals(CountdownStore.ReadError.Kind.noLongerCorrupt, readKind { store.preserveCorruptFileAndReset() })
        assertEquals(listOf(registration), store.load().registrations)
    }

    @Test fun `a failed reset keeps the damaged original and leaves no copy`() {
        documents.write(CountdownStore.LIBRARY, "{".encodeToByteArray())
        documents.beforeWrite = { if (it == CountdownStore.LIBRARY) throw IOException("fictional") }
        assertFailsWith<IOException> { store.preserveCorruptFileAndReset() }
        assertEquals("{", documents.read(CountdownStore.LIBRARY)?.decodeToString())
        assertTrue(documents.keys(CountdownStore.RECOVERY).isEmpty())
    }

    @Test fun `reset rejects a future format`() {
        val future = """{"version":3,"differentShape":true}""".encodeToByteArray()
        documents.write(CountdownStore.LIBRARY, future)
        assertEquals(CountdownStore.ReadError.Kind.unsafeFile, readKind { store.load() })
        assertEquals(CountdownStore.ReadError.Kind.unsafeFile, readKind { store.preserveCorruptFileAndReset() })
        assertContentEquals(future, documents.read(CountdownStore.LIBRARY))
        assertEquals(listOf(CountdownStore.LIBRARY), documents.keys(""))
    }

    @Test fun `class progress keeps the readable dates when another one is damaged`() {
        val period = SchoolDataPeriod(day("2032-10-05"))
        val first = CountdownCustomProgress(CountdownExamProgressKey.ClassDay(scope, day("2032-10-20")), day("2032-10-15"))
        val second = CountdownCustomProgress(
            CountdownExamProgressKey.ClassDay("b".repeat(64), day("2032-10-21")), day("2032-10-16"),
        )
        val saved = store.save(CountdownLibrary(), CountdownClassProgress(period, listOf(first, second)))
        val key = CountdownStore.PROGRESS + assertNotNull(saved.classProgressFile)
        val text = schoolData.read(key)!!.decodeToString()
        val damaged = text.replace("2032-10-16", "fictional damaged date").encodeToByteArray()
        assertFalse(damaged.contentEquals(text.encodeToByteArray()))
        schoolData.write(key, damaged)
        assertEquals(listOf(first), store.loadClassProgress(saved.classProgressFile, period).entries)
        assertContentEquals(damaged, schoolData.read(key))
        val replacement = store.save(saved, CountdownClassProgress(period, listOf(first)))
        assertEquals(listOf(first), store.loadClassProgress(replacement.classProgressFile, period).entries)
        store.discardUnusedClassProgress(replacement.classProgressFile)
        assertContentEquals(damaged, schoolData.read(key))
    }

    @Test fun `class progress is committed with the library and expires with the school data`() {
        val start = day("2032-05-02")
        val period = SchoolDataPeriod(start)
        val nextPeriod = SchoolDataPeriod(day("2032-10-01"))
        val entry = CountdownCustomProgress(CountdownExamProgressKey.ClassDay(scope, day("2032-05-15")), start)
        val progress = CountdownClassProgress(period, listOf(entry))
        val old = CountdownLibrary(
            version = 1, automatic = CountdownAutomatic(preferences = CountdownPreferences(progressStart = start)),
        )
        val (migrated, moved) = old.migrateProgress(entry.key)
        assertEquals(entry, moved)
        val automatic = migrated.automatic
        fun labeled(label: String) =
            migrated.copy(automatic = automatic.copy(preferences = automatic.preferences.copy(progressLabel = label)))
        val committed = store.save(labeled("試験まで"), progress)
        val reference = assertNotNull(committed.classProgressFile)
        assertEquals(committed, store.load())
        assertEquals(progress, store.loadClassProgress(reference, period))
        assertEquals(emptyList(), store.loadClassProgress(reference, nextPeriod).entries)
        assertFalse(scope in documents.read(CountdownStore.LIBRARY)!!.decodeToString())
        val tooLarge = labeled("a".repeat(2_000_000)).copy(classProgressFile = reference)
        assertFailsWith<IOException> { store.save(tooLarge, progress) }
        assertEquals(committed, store.load())
        assertEquals(progress, store.loadClassProgress(reference, period))
        assertEquals(1, schoolData.keys(CountdownStore.PROGRESS).size)
        schoolData.removeAll("")
        assertEquals("試験まで", store.load().automatic.preferences.displayedProgressLabel)
        assertEquals(emptyList(), store.loadClassProgress(reference, nextPeriod).entries)
    }

    @Test fun `migration keeps the old date when the class progress cannot be written`() {
        schoolData.beforeWrite = { throw IOException("fictional") }
        val start = day("2032-05-02")
        val exam = day("2032-05-15")
        val legacy = CountdownLibrary(
            version = 1,
            automatic = CountdownAutomatic(
                mode = CountdownExamMode.selectedClass,
                preferences = CountdownPreferences(progressStart = start, notifications = true),
            ),
        )
        val text = storageJson.encodeToString(CountdownLibrary.serializer(), legacy)
        documents.write(CountdownStore.LIBRARY, text.encodeToByteArray())
        val migrated = store.saveMigratingProgress(
            store.load(), CountdownExamProgressKey.ClassDay(scope, exam), CountdownClassProgress(SchoolDataPeriod(exam)),
        )
        assertEquals(migrated, store.load())
        assertEquals(CountdownLibrary.currentVersion, migrated.version)
        assertEquals(start, migrated.automatic.unlinkedProgressStart)
        assertNull(migrated.automatic.preferences.progressStart)
        assertTrue(migrated.automatic.preferences.showsProgress)
        assertTrue(migrated.automatic.preferences.notifications)
        assertNull(migrated.classProgressFile)
    }

    @Test fun `the progress label distinguishes the default from an empty text`() {
        val value = CountdownPreferences(progressStart = day("2032-04-02"))
        assertEquals(CountdownPreferences.defaultProgressLabel, value.displayedProgressLabel)
        val edited = value.copy(progressEnabled = false, progressLabel = " \t")
        val text = storageJson.encodeToString(CountdownPreferences.serializer(), edited)
        val restored = storageJson.decodeFromString(CountdownPreferences.serializer(), text)
        assertEquals(edited, restored)
        assertFalse(restored.showsProgress)
        assertEquals("", restored.displayedProgressLabel)
    }

    @Test fun `temporary access failure never authorizes a reset`() {
        val original = CountdownLibrary(registrations = listOf(personal("架空の予定", "2032-06-07")))
        store.save(original)
        val bytes = assertNotNull(documents.read(CountdownStore.LIBRARY))
        val unavailable = object : DocumentStore by documents {
            override fun read(key: String): ByteArray? = throw IOException()
        }
        val blocked = CountdownStore(unavailable, schoolData)
        assertFailsWith<IOException> { blocked.load() }
        assertFailsWith<IOException> { blocked.preserveCorruptFileAndReset() }
        assertEquals(listOf(CountdownStore.LIBRARY), documents.keys(""))
        assertContentEquals(bytes, documents.read(CountdownStore.LIBRARY))
        assertEquals(original, store.load())
    }
}
