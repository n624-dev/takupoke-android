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
import java.net.URI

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

internal fun applicationRules(
    subjects: List<Row> = listOf(name("架空略科A", "架空正式科目A"), name("架空略科A", "架空専用科目A", "4_XY")),
    teacherContexts: List<Row> = emptyList(),
) = rules(
    subjects, listOf(name("架空教員A", "架空正式教員A")),
    listOf(name("架空室A", "架空正式教室A"), name("留 架空室B", "架空正式教室B", international = true)),
    teacherContexts,
)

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
