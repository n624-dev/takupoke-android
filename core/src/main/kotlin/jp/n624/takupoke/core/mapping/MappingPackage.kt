package jp.n624.takupoke.core.mapping

import jp.n624.takupoke.core.changes.SchoolClassCatalog
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.time.Instant
import java.time.format.DateTimeParseException
import java.util.zip.ZipInputStream

/** The distributed ZIP: `manifest.json` with the digest of `mappings.json`. */
object MappingPackage {
    const val MAXIMUM_ARCHIVE_BYTES = 8 * 1024 * 1024
    private const val MAXIMUM_ENTRY_BYTES = 4 * 1024 * 1024
    private const val MANIFEST = "manifest.json"
    private const val MAPPINGS = "mappings.json"
    private const val NAME_LIMIT = 512

    private val versionPattern = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
    private val timePattern = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z")
    private val character = Regex("\\X")

    @Serializable
    private class Digest(val sha256: String, @Serializable(with = WireInt::class) val bytes: Int)

    @Serializable
    private class Manifest(
        @Serializable(with = WireInt::class) val schemaVersion: Int,
        val version: String,
        val publishedAt: String,
        val mappings: Digest,
    )

    fun validRevision(value: String): Boolean = MappingRevisionResult.isValidRevision(value)

    fun decode(
        zip: ByteArray,
        version: String,
        revision: String,
        archiveETag: String,
        fetchedAt: Instant = Instant.now(),
    ): SavedMapping {
        check(zip.isNotEmpty() && zip.size <= MAXIMUM_ARCHIVE_BYTES)
        check(validRevision(revision) && archiveETag.length in 1..256 && versionPattern.matches(version))
        val entries = extract(zip)
        val manifestBytes = entries.getValue(MANIFEST)
        val mappingBytes = entries.getValue(MAPPINGS)

        val manifestObject = objectWithKeys(manifestBytes, setOf("schemaVersion", "version", "publishedAt", "mappings"))
        check((manifestObject["mappings"] as? JsonObject)?.keys == setOf("sha256", "bytes"))
        val manifest = decode(Manifest.serializer(), manifestObject)
        check(manifest.schemaVersion in 1..2 && manifest.version == version)
        check(manifest.mappings.bytes == mappingBytes.size && manifest.mappings.sha256 == sha256(mappingBytes))
        check(isTimestamp(manifest.publishedAt))

        val sections = setOf("subjects", "teachers", "rooms")
        val contexts = if (manifest.schemaVersion == 2) setOf("teacherContexts") else emptySet()
        val mappingObject = objectWithKeys(mappingBytes, sections + contexts)
        for (row in sections.flatMap { rows(mappingObject, it) }) {
            check(setOf("alias", "fullName", "classes", "internationalStudent").containsAll(row.keys) && JsonNull !in row.values)
        }
        for (row in contexts.flatMap { rows(mappingObject, it) }) {
            check(row.keys == setOf("alias", "fullName", "subject", "className", "schoolYear"))
        }
        val rules = decode(MappingRules.serializer(), mappingObject)
        validate(rules, manifest.schemaVersion)
        return SavedMapping(
            revision = revision,
            version = version,
            schemaVersion = manifest.schemaVersion,
            archiveETag = archiveETag,
            archiveSHA256 = sha256(zip),
            publishedAt = manifest.publishedAt,
            fetchedAt = fetchedAt,
            rules = rules,
        )
    }

    fun validate(rules: MappingRules, schemaVersion: Int) {
        check(schemaVersion == 2 || (schemaVersion == 1 && rules.teacherContexts.isEmpty()))
        validateNames(rules.subjects, classesAllowed = true)
        validateNames(rules.teachers, classesAllowed = false)
        validateNames(rules.rooms, classesAllowed = false)
        val seen = mutableSetOf<List<String>>()
        for (rule in rules.teacherContexts) {
            check(isName(rule.alias) && isName(rule.fullName) && isName(rule.subject))
            check(rule.schoolYear in 2000..2099 && rule.className in SchoolClassCatalog.selectable)
            val subject = MappingRules.comparable(rule.subject)
            check(seen.add(listOf(MappingRules.canonical(rule.alias), rule.schoolYear.toString(), rule.className, subject)))
        }
    }

    private fun validateNames(rules: List<MappingRule>, classesAllowed: Boolean) {
        val seen = mutableSetOf<Pair<String, String>>()
        for (rule in rules) {
            check(isName(rule.alias) && isName(rule.fullName) && rule.internationalStudent != false)
            check(rule.internationalStudent == null || rule.alias.startsWith(MappingRules.INTERNATIONAL_PREFIX))
            val classes = rule.classes
            if (classes != null) {
                check(classesAllowed && classes.size in 1..100)
                check(classes.all { it.isNotEmpty() && fits(it, 128) })
            }
            for (className in classes ?: listOf("")) check(seen.add(MappingRules.canonical(rule.alias) to className))
        }
    }

    private fun isName(value: String): Boolean = value.isNotEmpty() && fits(value, NAME_LIMIT) && value == value.trim()

    /** Limits count characters as written, not UTF-16 units. */
    private fun fits(value: String, limit: Int): Boolean = value.length <= limit || character.findAll(value).count() <= limit

    private fun isTimestamp(value: String): Boolean = timePattern.matches(value) && try {
        Instant.parse(value)
        true
    } catch (_: DateTimeParseException) {
        false
    }

    /** Reading an entry to its end also verifies its CRC and declared size. */
    private fun extract(zip: ByteArray): Map<String, ByteArray> {
        val entries = mutableMapOf<String, ByteArray>()
        try {
            ZipInputStream(zip.inputStream()).use { archive ->
                while (true) {
                    val entry = archive.nextEntry ?: break
                    check(entry.name in setOf(MANIFEST, MAPPINGS) && entry.name !in entries)
                    entries[entry.name] = readBounded(archive)
                }
            }
        } catch (_: IOException) {
            throw MappingError.InvalidPackage()
        }
        check(entries.size == 2)
        return entries
    }

    private fun readBounded(stream: InputStream): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(32 * 1024)
        while (true) {
            val count = stream.read(buffer)
            if (count < 0) return output.toByteArray()
            check(output.size() + count <= MAXIMUM_ENTRY_BYTES)
            output.write(buffer, 0, count)
        }
    }

    private fun objectWithKeys(data: ByteArray, keys: Set<String>): JsonObject {
        val value = try {
            wireJson.parseToJsonElement(data.decodeToString(throwOnInvalidSequence = true)) as? JsonObject
        } catch (_: SerializationException) {
            null
        } catch (_: CharacterCodingException) {
            null
        }
        return value?.takeIf { it.keys == keys } ?: throw MappingError.InvalidPackage()
    }

    private fun rows(value: JsonObject, key: String): List<JsonObject> = (value[key] as? JsonArray)
        ?.map { it as? JsonObject ?: throw MappingError.InvalidPackage() }
        ?: throw MappingError.InvalidPackage()

    private fun <T> decode(serializer: KSerializer<T>, value: JsonElement): T = try {
        wireJson.decodeFromJsonElement(serializer, value)
    } catch (_: IllegalArgumentException) {
        throw MappingError.InvalidPackage()
    }

    private fun sha256(data: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

    private fun check(condition: Boolean) {
        if (!condition) throw MappingError.InvalidPackage()
    }
}
