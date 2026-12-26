package jp.n624.takupoke.core.common

import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonPrimitive

class StorageTest {
    private val roots = mutableListOf<File>()

    private fun root(): File = Files.createTempDirectory("takupoke-test").toFile().also(roots::add)

    @AfterTest fun clean() = roots.forEach { it.deleteRecursively() }

    private fun period(day: String) = SchoolDataPeriod(requireNotNull(SchoolDate(iso8601 = day)))

    private fun File.seed(names: List<String>) = names.forEach {
        val directory = resolve(it).apply { mkdirs() }
        directory.resolve("data").writeText("synthetic")
    }

    @Test fun preferencesKeepOneFlowPerKeyAndTheirDefaults() {
        val store = MemoryPreferences(mapOf("mainColor" to JsonPrimitive("unknown-future-choice"), "wrong" to JsonPrimitive(3)))
        val classes = store.string("timetableSelectedClasses")
        assertSame(classes, store.string("timetableSelectedClasses"))
        assertEquals("", classes.value)
        assertFalse(classes.isSet)
        classes.value = "3_XY"
        assertEquals("3_XY", classes.flow.value)
        assertTrue(classes.isSet)
        classes.clear()
        assertEquals("", classes.value)
        assertNull(store.element("timetableSelectedClasses"))
        assertEquals("", store.string("wrong").value)
        assertEquals(MainColor.systemDefault, MainColor.of(store.optionalString("mainColor").value))
        assertEquals(
            listOf("デフォルト", "青", "緑", "黄色", "オレンジ", "赤", "ピンク", "紫"),
            MainColor.entries.map { it.title },
        )
    }

    @Test fun aFailedTransactionChangesNothing() {
        val store = MemoryDocumentStore()
        store.write("links/saved", byteArrayOf(1))
        assertFailsWith<IOException> {
            store.transaction {
                store.write("links/saved", byteArrayOf(2))
                store.remove("links/other")
                throw IOException()
            }
        }
        assertContentEquals(byteArrayOf(1), store.read("links/saved"))
        assertFailsWith<IllegalStateException> {
            store.transaction {
                store.write("links/saved", byteArrayOf(3))
                runCatching { store.transaction { throw IOException() } }
            }
        }
        assertContentEquals(byteArrayOf(1), store.read("links/saved"))
        store.removeAll("links/")
        assertEquals(emptyList(), store.keys(""))
    }

    @Test fun retentionDeletesOnlyPrivateDataAndCommitsAfterwards() {
        val root = root()
        val retention = SchoolDataRetention(root)
        assertNull(retention.installedPeriod())
        root.seed(SchoolDataRetention.privatePaths + listOf("SchoolEventsAPI", "unrelated"))
        assertTrue(retention.hasPrivateData)
        retention.replace(period("2032-04-01"))
        assertFalse(retention.hasPrivateData)
        assertTrue(File(root, "SchoolEventsAPI/data").exists() && File(root, "unrelated/data").exists())

        root.seed(listOf("SchoolMaterials", "NameMappings"))
        assertFailsWith<SchoolDataRetention.Failure.Cleanup> {
            retention.replace(period("2032-10-01"), remove = { file ->
                if (file.name == "NameMappings") throw IOException()
                file.deleteRecursively()
            })
        }
        assertEquals(period("2032-04-01"), retention.installedPeriod())
        assertFailsWith<SchoolDataRetention.Failure.MarkerWrite> {
            retention.replace(period("2032-10-01"), write = { _, _ -> throw IOException() })
        }
        assertEquals(period("2032-04-01"), retention.installedPeriod())
        retention.replace(period("2032-10-01"))
        assertEquals(period("2032-10-01"), retention.installedPeriod())
    }

    @Test fun unreadableAndInvalidMarkersAreDifferentFailures() {
        val root = root()
        val retention = SchoolDataRetention(root)
        val marker = File(root, "school-data-period.json")
        listOf("", "not json", "{", "null", """{"schoolYear":2032,"half":3}""", """{"schoolYear":0,"half":1}""").forEach {
            marker.writeText(it)
            assertFailsWith<SchoolDataRetention.Failure.InvalidMarker>(it) { retention.installedPeriod() }
            assertEquals(it, marker.readText())
        }
        assertFailsWith<SchoolDataRetention.Failure.UnreadableMarker> { retention.installedPeriod { throw IOException() } }
        marker.delete()
        marker.mkdirs()
        assertFailsWith<SchoolDataRetention.Failure.UnreadableMarker> { retention.installedPeriod() }
    }

    @Test fun retentionVerifiesGrantReleaseBeforeCommittingAndProtectsProvenSelections() {
        val root = root()
        val old = period("2032-04-01")
        val current = period("2032-10-01")
        SchoolDataRetention(root).replace(old)
        var blocked = true
        var releases = 0
        val retention = SchoolDataRetention(root) {
            releases++
            if (blocked) throw IOException()
        }
        assertFailsWith<SchoolDataRetention.Failure.Cleanup> { retention.replace(current) }
        assertEquals(old, retention.installedPeriod())
        blocked = false
        retention.replace(current)
        assertEquals(2, releases)
        val marker = File(root, "school-data-period.json")
        marker.writeText("{")
        assertTrue(retention.restoreInvalidPeriod(current))
        assertEquals(2, releases)
        marker.writeText("{")
        assertFalse(retention.restoreInvalidPeriod(period("2033-04-01")))
        assertEquals(3, releases)
    }

    @Test fun recoveryKeepsProvenDataAndSetsUnverifiedDataAside() {
        val current = period("2032-10-01")
        for (hasProof in listOf(false, true)) {
            val root = root()
            val retention = SchoolDataRetention(root)
            if (hasProof) retention.replace(current)
            val marker = File(root, "school-data-period.json").apply { writeText("{fictional-broken-marker") }
            root.seed(listOf("SchoolMaterials", "SpecialSchedules", "SchoolEventsAPI"))
            if (!hasProof) {
                assertFailsWith<SchoolDataRetention.Failure.Recovery> {
                    retention.restoreInvalidPeriod(current) { source, target ->
                        if (source.name == "SpecialSchedules") throw IOException()
                        check(source.renameTo(target))
                    }
                }
                assertEquals("{fictional-broken-marker", marker.readText())
            }
            assertEquals(hasProof, retention.restoreInvalidPeriod(current))
            assertEquals(current, retention.installedPeriod())
            val archive = File(root, "SchoolDataUnverifiedPeriod").listFiles()!!.single()
            assertEquals("{fictional-broken-marker", File(archive, marker.name).readText())
            for (name in listOf("SchoolMaterials", "SpecialSchedules")) {
                assertEquals(hasProof, File(root, "$name/data").exists())
                assertEquals(!hasProof, File(archive, "$name/data").exists())
            }
            assertTrue(File(root, "SchoolEventsAPI/data").exists())
            retention.replace(period("2033-04-01"))
            assertFalse(archive.exists())
        }
    }

    @Test fun colorSelectionPublishesImmediatelyAndOnlyClearsItsOwnKey() {
        val store = MemoryPreferences()
        val color = store.optionalString(MainColor.storageKey)
        val selection = store.string("timetableSelectedClasses")
        selection.value = "fictional-class"
        assertEquals(MainColor.systemDefault, MainColor.of(color.value))
        assertNull(store.element(MainColor.storageKey))
        val observed = store.optionalString(MainColor.storageKey).flow
        for (choice in MainColor.entries.drop(1) + listOf(MainColor.green, MainColor.orange, MainColor.purple, MainColor.systemDefault, MainColor.blue)) {
            if (choice == MainColor.systemDefault) color.clear() else color.value = choice.rawValue
            assertEquals(choice, MainColor.of(observed.value))
            val expected = choice.rawValue.takeUnless { choice == MainColor.systemDefault }
            assertEquals(expected?.let { JsonPrimitive(it) }, store.element(MainColor.storageKey))
            assertEquals("fictional-class", selection.value)
        }
    }

    @Test fun aBlockedArchiveNeverMovesPrivateDataOrTheMarker() {
        val root = root()
        val marker = root.resolve("school-data-period.json").apply { writeText("broken") }
        root.seed(listOf("SchoolMaterials", "SchoolEventsAPI"))
        val obstacle = root.resolve("SchoolDataUnverifiedPeriod").apply { writeText("occupied") }
        val retention = SchoolDataRetention(root)
        val next = period("2032-10-01")
        assertFailsWith<SchoolDataRetention.Failure.InvalidMarker> { retention.installedPeriod() }
        assertFailsWith<SchoolDataRetention.Failure.Recovery> { retention.restoreInvalidPeriod(next) }
        assertEquals("occupied", obstacle.readText())
        assertEquals("broken", marker.readText())
        assertEquals("synthetic", root.resolve("SchoolMaterials/data").readText())
        assertEquals("synthetic", root.resolve("SchoolEventsAPI/data").readText())
        assertFalse(root.resolve("school-data-period-proof.json").exists())
    }

    @Test fun aFailedProofWriteKeepsThePendingArchiveUntilRecoveryCommits() {
        val root = root()
        val marker = root.resolve("school-data-period.json").apply { writeText("broken") }
        val proof = root.resolve("school-data-period-proof.json").apply { mkdir() }
        root.seed(listOf("SchoolMaterials", "SchoolEventsAPI", "preferences", "originals"))
        val retention = SchoolDataRetention(root)
        val next = period("2032-10-01")
        assertFailsWith<SchoolDataRetention.Failure.Recovery> { retention.restoreInvalidPeriod(next) }
        val archives = root.resolve("SchoolDataUnverifiedPeriod")
        val pending = archives.resolve("pending")
        assertEquals("broken", pending.resolve(marker.name).readText())
        assertEquals("synthetic", pending.resolve("SchoolMaterials/data").readText())
        assertEquals("broken", marker.readText())
        assertTrue(proof.delete())
        assertFalse(retention.restoreInvalidPeriod(next))
        assertEquals(next, retention.installedPeriod())
        assertFalse(pending.exists())
        val saved = archives.listFiles()!!.single()
        assertEquals("broken", saved.resolve(marker.name).readText())
        assertEquals("synthetic", saved.resolve("SchoolMaterials/data").readText())
        retention.replace(period("2033-04-01"))
        assertFalse(archives.exists())
        for (name in listOf("SchoolEventsAPI", "preferences", "originals")) {
            assertEquals("synthetic", root.resolve("$name/data").readText())
        }
    }
}
