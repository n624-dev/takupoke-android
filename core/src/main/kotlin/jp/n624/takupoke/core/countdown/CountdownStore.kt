package jp.n624.takupoke.core.countdown

import java.io.IOException
import java.util.UUID
import jp.n624.takupoke.core.common.DocumentStore
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.common.storageJson
import kotlinx.serialization.Required
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

@Serializable
data class CountdownClassProgress(val period: SchoolDataPeriod, @Required val entries: List<CountdownCustomProgress> = emptyList())

/**
 * The registrations and settings, kept in [documents]. The progress dates of a class exam go to [schoolData],
 * which is emptied in April and October.
 */
class CountdownStore(private val documents: DocumentStore, private val schoolData: DocumentStore) {
    class ReadError(val kind: Kind) : Exception(kind.name) {
        @Suppress("EnumEntryName")
        enum class Kind { corrupt, unsafeFile, noLongerCorrupt }
    }

    @Serializable
    private data class LibraryVersion(val version: Int)

    fun load(): CountdownLibrary = documents.read(LIBRARY)?.let(::decode) ?: CountdownLibrary()

    /** Preserve the unreadable original before installing an empty library. */
    fun preserveCorruptFileAndReset() {
        documents.transaction {
            val bytes = documents.read(LIBRARY)
            if (bytes == null || !isCorrupt(bytes)) throw ReadError(ReadError.Kind.noLongerCorrupt)
            documents.write("$RECOVERY${UUID.randomUUID()}", bytes)
            save(CountdownLibrary())
        }
    }

    private fun isCorrupt(bytes: ByteArray): Boolean = try {
        decode(bytes)
        false
    } catch (error: ReadError) {
        if (error.kind != ReadError.Kind.corrupt) throw error
        true
    }

    private fun decode(bytes: ByteArray): CountdownLibrary {
        val text = bytes.decodeToString()
        // An installation running an older app must preserve future settings.
        val version = decoded { storageJson.decodeFromString(LibraryVersion.serializer(), text).version }
        if (version != null && version > CountdownLibrary.currentVersion) throw ReadError(ReadError.Kind.unsafeFile)
        val library = decoded { storageJson.decodeFromString(CountdownLibrary.serializer(), text) }
        if (library == null || !library.valid) throw ReadError(ReadError.Kind.corrupt)
        return library
    }

    fun save(library: CountdownLibrary) {
        require(library.version == CountdownLibrary.currentVersion && library.valid) { "The countdown settings are invalid" }
        documents.write(LIBRARY, limited(storageJson.encodeToString(CountdownLibrary.serializer(), library)))
    }

    fun loadClassProgress(file: UUID?, period: SchoolDataPeriod): CountdownClassProgress {
        val empty = CountdownClassProgress(period)
        val text = file?.let { schoolData.read(PROGRESS + it) }?.decodeToString() ?: return empty
        decodeClassProgress(text)?.let { return if (it.period == period) it else empty }
        // One damaged entry does not discard the others.
        val fields = decoded { storageJson.parseToJsonElement(text) } as? JsonObject
        val saved = fields?.get("period")
            ?.let { decoded { storageJson.decodeFromJsonElement(SchoolDataPeriod.serializer(), it) } }
        val rows = fields?.get("entries") as? JsonArray
        if (fields?.keys != setOf("period", "entries") || saved == null || rows == null) throw ReadError(ReadError.Kind.corrupt)
        if (saved != period) return empty
        val entries = rows.mapNotNull { row ->
            decoded { storageJson.decodeFromJsonElement(CountdownCustomProgress.serializer(), row) }
                ?.takeIf { CountdownCustomProgress.valid(listOf(it), isPrivate = true) }
        }
        val readable = entries.groupBy { it.key }.values.filter { it.distinct().size == 1 }.map { it.first() }
        return CountdownClassProgress(period, readable)
    }

    private fun decodeClassProgress(text: String): CountdownClassProgress? =
        decoded { storageJson.decodeFromString(CountdownClassProgress.serializer(), text) }
            ?.takeIf { CountdownCustomProgress.valid(it.entries, isPrivate = true) }

    fun saveMigratingProgress(
        library: CountdownLibrary,
        to: CountdownExamProgressKey?,
        classProgress: CountdownClassProgress?,
    ): CountdownLibrary {
        val target = to.takeIf { it?.isPrivate != true || classProgress != null }
        val (migrated, entry) = library.migrateProgress(target)
        if (entry == null || classProgress == null) return migrated.also(::save)
        return try {
            save(migrated, classProgress.copy(entries = classProgress.entries + entry))
        } catch (_: Exception) {
            // Keep the old date for an explicit choice when the class progress cannot be written.
            library.migrateProgress(null).first.also(::save)
        }
    }

    /**
     * Publishes new class progress by replacing its name in the library. An unsuccessful write leaves
     * the previous name and content readable.
     */
    fun save(library: CountdownLibrary, with: CountdownClassProgress): CountdownLibrary {
        require(CountdownCustomProgress.valid(with.entries, isPrivate = true)) { "The class progress is invalid" }
        val next = library.copy(classProgressFile = if (with.entries.isEmpty()) null else UUID.randomUUID())
        val staged = next.classProgressFile?.let { PROGRESS + it }
        try {
            if (staged != null) {
                schoolData.write(staged, limited(storageJson.encodeToString(CountdownClassProgress.serializer(), with)))
            }
            save(next)
        } catch (error: Exception) {
            staged?.let { runCatching { schoolData.remove(it) } }
            throw error
        }
        library.classProgressFile?.let { removeReadableClassProgress(PROGRESS + it) }
        return next
    }

    fun discardUnusedClassProgress(keeping: UUID?) {
        val used = keeping?.let { PROGRESS + it }
        runCatching { schoolData.keys(PROGRESS) }.getOrDefault(emptyList())
            .filter { it != used }.forEach(::removeReadableClassProgress)
    }

    /** Damaged content stays, so that it is not lost before the school data expires. */
    private fun removeReadableClassProgress(key: String) {
        runCatching {
            val text = schoolData.read(key)?.decodeToString()
            if (text != null && decodeClassProgress(text) != null) schoolData.remove(key)
        }
    }

    private fun limited(text: String): ByteArray =
        text.encodeToByteArray().also { if (it.size > MAXIMUM_BYTES) throw IOException("The countdown data is too large") }

    companion object {
        internal const val LIBRARY = "countdown/library"
        internal const val RECOVERY = "countdown/recovery/"
        internal const val PROGRESS = "countdown/progress/"
        private const val MAXIMUM_BYTES = 2_000_000
    }
}

/** The decoded value, or null when the content is damaged. SerializationException is an IllegalArgumentException. */
internal inline fun <T> decoded(block: () -> T): T? = try {
    block()
} catch (_: IllegalArgumentException) {
    null
}
