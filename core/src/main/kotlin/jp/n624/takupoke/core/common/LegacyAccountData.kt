package jp.n624.takupoke.core.common

import java.time.Instant
import jp.n624.takupoke.core.links.LinksPayload
import jp.n624.takupoke.core.links.LinksResponse
import jp.n624.takupoke.core.links.SavedLinks
import jp.n624.takupoke.core.mapping.MappingPackage
import jp.n624.takupoke.core.mapping.MappingRules
import jp.n624.takupoke.core.mapping.SavedMapping
import jp.n624.takupoke.core.times.SavedTimetableTimes
import jp.n624.takupoke.core.times.TimetableTimes
import kotlinx.serialization.json.Json

/** The downloaded data of version 0.1.1 as rows of its `value_store`, converted to the values of the new models. */
@Suppress("EnumEntryName")
enum class LegacyAccountData(val key: String, private val revisionKey: String) {
    links("links", "revision:links-revision") {
        override fun convert(value: String, row: Row, store: DocumentStore) {
            val payload = json.decodeFromString<LinksPayload>(value).validated()
            require(payload.access == null)
            // 0.1.1 did not keep the ETag. A server that disagrees with this one just sends the list again.
            val tag = "\"${payload.linksVersion}\""
            require(LinksResponse.validETag(tag))
            store.write("links/saved", SavedLinks.serializer(), SavedLinks(payload, tag, row.fetchedAt, row.revision).validated())
        }
    },
    mapping("mapping", "revision:mapping-revision") {
        override fun convert(value: String, row: Row, store: DocumentStore) {
            val rules = json.decodeFromString<MappingRules>(value)
            val schema = if (rules.teacherContexts.isEmpty()) 1 else 2
            require(MappingPackage.validRevision(row.revision))
            MappingPackage.validate(rules, schema)
            val saved = SavedMapping(
                revision = row.revision, version = row.version, schemaVersion = schema, archiveETag = "",
                // Only tells one edition from another.
                archiveSHA256 = "0.1.1-${row.revision}", publishedAt = "", fetchedAt = row.fetchedAt, rules = rules,
            )
            store.write("mapping/saved", SavedMapping.serializer(), saved)
        }
    },
    times("times", "revision:timetable-times-revision") {
        override fun convert(value: String, row: Row, store: DocumentStore) {
            val data = json.decodeFromString<TimetableTimes>(value).validated()
            require(MappingPackage.validRevision(row.revision))
            store.write(
                "times/saved", SavedTimetableTimes.serializer(), SavedTimetableTimes(row.revision, row.fetchedAt, data),
            )
        }
    };

    protected class Row(val revision: String, val version: String, val fetchedAt: Instant)

    protected abstract fun convert(value: String, row: Row, store: DocumentStore)

    /**
     * Newer data in [store] stays. A value that does not fit the present rules is left out and downloaded again. A failed write throws.
     */
    fun import(rows: Map<String, String>, store: DocumentStore) {
        val value = rows[key] ?: return
        if (store.read("$key/saved") != null) return
        val fetchedAt = rows["fetched:$key"]?.toLongOrNull()?.let(Instant::ofEpochMilli) ?: Instant.EPOCH
        val memory = MemoryDocumentStore()
        try {
            convert(value, Row(rows[revisionKey].orEmpty(), rows["version:$key"].orEmpty(), fetchedAt), memory)
        } catch (_: Exception) {
            return
        }
        store.write("$key/saved", requireNotNull(memory.read("$key/saved")))
    }

    protected val json: Json get() = legacyJson
}

private val legacyJson = Json { ignoreUnknownKeys = true }
