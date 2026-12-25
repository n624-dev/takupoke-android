package jp.n624.takupoke.core.mapping

import jp.n624.takupoke.core.changes.ScheduleChange
import jp.n624.takupoke.core.common.HttpNetwork
import jp.n624.takupoke.core.common.HttpRequest
import jp.n624.takupoke.core.common.HttpResponse
import jp.n624.takupoke.core.pdf.PDFLesson
import jp.n624.takupoke.core.special.TimetableLessonNames
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.ByteArrayOutputStream
import java.net.URI
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal typealias Row = Map<String, Any>

internal val fictionalRevision = "A".repeat(43)

/** Answers every request in the test itself and records it. */
internal class StubNetwork(var answer: (HttpRequest) -> HttpResponse) : HttpNetwork {
    val requests = mutableListOf<HttpRequest>()

    override suspend fun read(request: HttpRequest, maximum: Int): HttpResponse {
        requests += request
        return answer(request)
    }
}

internal val HttpRequest.host: String get() = URI(url).host
internal val HttpRequest.path: String get() = URI(url).path

internal fun json(value: Any?): JsonElement = when (value) {
    null -> JsonNull
    is JsonElement -> value
    is Map<*, *> -> JsonObject(value.entries.associate { (key, item) -> key as String to json(item) })
    is List<*> -> JsonArray(value.map(::json))
    is Boolean -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    else -> JsonPrimitive(value as String)
}

internal fun name(alias: String, fullName: String, vararg classes: String, international: Boolean = false): Row = buildMap {
    put("alias", alias)
    put("fullName", fullName)
    if (classes.isNotEmpty()) put("classes", classes.toList())
    if (international) put("internationalStudent", true)
}

internal fun context(alias: String, fullName: String, subject: String, className: String, schoolYear: Int): Row = mapOf(
    "alias" to alias, "fullName" to fullName, "subject" to subject, "className" to className, "schoolYear" to schoolYear,
)

internal fun rules(
    subjects: List<Row> = emptyList(),
    teachers: List<Row> = emptyList(),
    rooms: List<Row> = emptyList(),
    contexts: List<Row> = emptyList(),
): MappingRules = Json.decodeFromJsonElement(
    MappingRules.serializer(),
    json(mapOf("subjects" to subjects, "teachers" to teachers, "rooms" to rooms, "teacherContexts" to contexts)),
)

internal fun zip(entries: List<Pair<String, ByteArray>>): ByteArray {
    val output = ByteArrayOutputStream()
    ZipOutputStream(output).use { archive ->
        for ((name, data) in entries) {
            archive.putNextEntry(ZipEntry(name))
            archive.write(data)
            archive.closeEntry()
        }
    }
    return output.toByteArray()
}

internal fun mappingPackage(
    subjects: List<Row> = listOf(name("架空略科A", "架空正式科目A"), name("架空略科A", "架空専用科目A", "4_XY")),
    teacherContexts: List<Row>? = null,
    corruptDigest: Boolean = false,
    extraEntry: Boolean = false,
    manifestChanges: Row = emptyMap(),
): ByteArray {
    val rules = buildMap {
        put("subjects", subjects)
        put("teachers", listOf(name("架空教員A", "架空正式教員A")))
        put("rooms", listOf(name("架空室A", "架空正式教室A"), name("留 架空室B", "架空正式教室B", international = true)))
        if (teacherContexts != null) put("teacherContexts", teacherContexts)
    }
    val mapping = json(rules).toString().encodeToByteArray()
    val digest = MessageDigest.getInstance("SHA-256").digest(mapping).joinToString("") { "%02x".format(it) }
    val manifest = mapOf(
        "schemaVersion" to if (teacherContexts == null) 1 else 2,
        "version" to "v1",
        "publishedAt" to "2032-01-02T03:04:05Z",
        "mappings" to mapOf("sha256" to if (corruptDigest) "0".repeat(64) else digest, "bytes" to mapping.size),
    ) + manifestChanges
    val extra = if (extraEntry) listOf("unexpected.txt" to "x".encodeToByteArray()) else emptyList()
    return zip(listOf("manifest.json" to json(manifest).toString().encodeToByteArray(), "mappings.json" to mapping) + extra)
}

internal fun decodePackage(zip: ByteArray, version: String = "v1"): SavedMapping =
    MappingPackage.decode(zip, version, fictionalRevision, archiveETag = "\"zip\"")

internal fun fictionalChange(
    after: String,
    before: String = "",
    teacher: String = "",
    room: String = "",
    className: String = "4_XY",
    date: String = "2032-10-01",
    period: String = "1",
    note: String = "",
    kind: String? = null,
    sourceRow: Int? = null,
) = ScheduleChange(
    changeDate = date, className = className, period = period, beforeSubject = before, afterSubject = after,
    teacher = teacher, room = room, note = note, rawText = "", canonicalText = "", changeKind = kind, sourceRow = sourceRow,
)

internal fun fictionalLesson(className: String, subject: String, weekday: Int = 1, period: Int = 1) =
    PDFLesson(className, weekday, period, TimetableLessonNames(subject), sourceText = subject, page = 1)
