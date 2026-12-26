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
}
