package jp.n624.takupoke.core.common

import java.time.Instant
import jp.n624.takupoke.core.links.SavedLinks
import jp.n624.takupoke.core.mapping.SavedMapping
import jp.n624.takupoke.core.times.SavedTimetableTimes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class LegacyAccountDataTest {
    private val revision = "A".repeat(43)
    private val link = """{"id":"link","categoryId":"c","label":"架空リンク","href":"https://example.invalid/","color":"blue",""" +
        """"visible":true,"sortOrder":1,"recommended":false,"recommendationOrder":0,"searchAliases":[],"searchTerms":"架空リンク"}"""
    private val rows = mapOf(
        "links" to """{"version":"v1","linksVersion":"sha256-${"a".repeat(64)}","categories":[""" +
            """{"id":"c","label":"架空分類","sortOrder":1,"buttons":[$link]}]}""",
        "revision:links-revision" to revision, "fetched:links" to "1000",
        "mapping" to """{"subjects":[{"alias":"架A","fullName":"架空科目A"}],"teachers":[],"rooms":[]}""",
        "revision:mapping-revision" to revision, "version:mapping" to "v1", "fetched:mapping" to "2000",
        "times" to """{"schemaVersion":1,"days":[]}""",
        "revision:timetable-times-revision" to revision, "fetched:times" to "3000",
    )

    private fun import(rows: Map<String, String>, store: DocumentStore = MemoryDocumentStore()): DocumentStore {
        LegacyAccountData.entries.forEach { it.import(rows, store) }
        return store
    }

    @Test fun everyValueKeepsItsRevisionAndDate() {
        val store = import(rows)
        val links = store.read("links/saved", SavedLinks.serializer())!!
        assertEquals("架空リンク", links.payload.categories.single().buttons.single().label)
        assertEquals(revision to Instant.ofEpochMilli(1000), links.revision to links.checkedAt)
        val mapping = store.read("mapping/saved", SavedMapping.serializer())!!
        assertEquals("架空科目A", mapping.rules.subjects.single().fullName)
        assertEquals(revision to Instant.ofEpochMilli(2000), mapping.revision to mapping.fetchedAt)
        assertEquals(Instant.ofEpochMilli(3000), store.read("times/saved", SavedTimetableTimes.serializer())!!.fetchedAt)
    }

    @Test fun unusableValuesAreLeftOutAndNewerDataStays() {
        val damaged = import(rows + ("mapping" to "{") + ("revision:timetable-times-revision" to "?"))
        assertNull(damaged.read("mapping/saved"))
        assertNull(damaged.read("times/saved"))
        assertEquals(listOf("links/saved"), damaged.keys(""))

        val store = MemoryDocumentStore().apply { write("times/saved", byteArrayOf(1)) }
        import(rows, store)
        assertEquals(1, store.read("times/saved")!!.size)
    }
}
