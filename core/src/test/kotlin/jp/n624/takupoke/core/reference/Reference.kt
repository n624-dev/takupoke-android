package jp.n624.takupoke.core.reference

import java.time.Instant
import java.time.LocalDate
import jp.n624.takupoke.core.changes.ScheduleChange
import jp.n624.takupoke.core.common.SchoolDate
import jp.n624.takupoke.core.l10n.AppLanguage
import jp.n624.takupoke.core.l10n.L10n
import jp.n624.takupoke.core.pdf.PDFAnalysis
import jp.n624.takupoke.core.pdf.PDFGlyph
import jp.n624.takupoke.core.pdf.PDFPageLayout
import jp.n624.takupoke.core.pdf.PDFRule
import jp.n624.takupoke.core.special.SpecialScheduleAnalysis
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.special.SpecialScheduleLesson
import kotlin.math.abs
import kotlin.test.fail
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.double
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/** Results of the unmodified iOS sources (65c8bbc0) for made-up inputs. See scripts/ios-reference. */
object Reference {
    val epoch: Instant = Instant.EPOCH
    private val json = Json { ignoreUnknownKeys = true }

    /** The expected wording is Japanese. */
    fun load(name: String): JsonElement {
        L10n.language = AppLanguage.JAPANESE
        val file = requireNotNull(javaClass.getResource("/reference/$name.json")) { "Missing reference: $name" }
        return json.parseToJsonElement(file.readText())
    }

    fun cases(name: String): List<JsonObject> = load(name).objects()

    /** Swift stores a date as seconds since 2001; every parse date in the reference is the epoch. */
    fun timetable(value: JsonElement): PDFAnalysis = json.decodeFromJsonElement(
        JsonObject(value.jsonObject + ("parsedAt" to JsonPrimitive(epoch.toString()))),
    )

    fun specials(value: JsonElement): List<SpecialScheduleAnalysis> = value.objects().map { special ->
        SpecialScheduleAnalysis(
            kind = SpecialScheduleKind.valueOf(special.text("kind")), sourceDigest = "fictional", sourceName = "fictional.pdf",
            parsedAt = epoch, schoolYear = special.int("schoolYear"), coveredDates = special.texts("coveredDates"),
            coveredClasses = special.texts("coveredClasses"),
            periodTimes = special.obj("periodTimes").entries.associate { (period, time) ->
                period.toInt() to time.jsonObject.text("start") + "〜" + time.jsonObject.text("end")
            },
            lessons = special.list("lessons").map { it.jsonObject }.map { lesson ->
                SpecialScheduleLesson(
                    date = lesson.text("date"), className = lesson.text("className"), period = lesson.int("period"),
                    spanStart = lesson.int("spanStart"), spanEnd = lesson.int("spanEnd"), timeRange = null,
                    lines = lesson.texts("lines"), page = lesson.int("page"), sourceClassName = lesson.textOrNull("sourceClassName"),
                )
            },
            dedicatedTimeDate = special.textOrNull("dedicatedTimeDate"),
        )
    }

    fun change(row: JsonObject) = ScheduleChange(
        changeDate = row.text("changeDate"), className = row.text("className"), period = row.text("period"),
        beforeSubject = row.text("beforeSubject"), afterSubject = row.text("afterSubject"), teacher = row.text("teacher"),
        room = row.text("room"), note = row.text("note"), rawText = row.text("rawText"), canonicalText = row.text("canonicalText"),
    )

    fun json(row: ScheduleChange): Map<String, Any?> = mapOf(
        "changeDate" to row.changeDate, "className" to row.className, "period" to row.period,
        "beforeSubject" to row.beforeSubject, "afterSubject" to row.afterSubject, "teacher" to row.teacher,
        "room" to row.room, "note" to row.note, "rawText" to row.rawText, "canonicalText" to row.canonicalText,
    )

    /** Replays the drawing commands of a made-up page: `W text x y step` and `L x1 y1 x2 y2`. */
    fun page(value: JsonObject): PDFPageLayout {
        val ordered = value.flag("ordered")
        val height = value.number("glyphHeight")
        val glyphs = mutableListOf<PDFGlyph>()
        val rules = mutableListOf<PDFRule>()
        var line = 0
        for (command in value.text("draw").split("\n")) {
            val fields = command.split("\t")
            if (fields[0] == "L") {
                val (x1, y1, x2, y2) = fields.drop(1).map(String::toDouble)
                rules += PDFRule(x1, y1, x2, y2)
                continue
            }
            val (x, y, step) = fields.drop(2).map(String::toDouble)
            fields[1].codePoints().toArray().forEachIndexed { index, character ->
                glyphs += PDFGlyph(
                    text = Character.toString(character), x = x + index * step, y = y, width = step, height = height,
                    sourceLine = line.takeIf { ordered }, sourceOrder = glyphs.size.takeIf { ordered },
                )
            }
            line += 1
        }
        return PDFPageLayout(value.number("width"), value.number("height"), glyphs, rules)
    }

    /** The reference writes the range mark in its fullwidth form. */
    fun clock(value: String?): String? = value?.replace("〜", "～")

    fun rounded(value: Double): Double = Math.round(value * 1_000_000) / 1_000_000.0
}

fun day(value: String): LocalDate = requireNotNull(SchoolDate(iso8601 = value)) { "Invalid day $value" }

fun JsonElement.objects(): List<JsonObject> = jsonArray.map { it.jsonObject }
fun JsonElement?.orNull(): JsonElement? = this?.takeUnless { it is JsonNull }
fun JsonObject.obj(key: String): JsonObject = getValue(key).jsonObject
fun JsonObject.list(key: String): JsonArray = getValue(key).jsonArray
fun JsonObject.text(key: String): String = getValue(key).jsonPrimitive.content
fun JsonObject.textOrNull(key: String): String? = get(key).orNull()?.jsonPrimitive?.content
fun JsonObject.texts(key: String): List<String> = list(key).map { it.jsonPrimitive.content }
fun JsonObject.int(key: String): Int = getValue(key).jsonPrimitive.int
fun JsonObject.intOrNull(key: String): Int? = get(key).orNull()?.jsonPrimitive?.int
fun JsonObject.ints(key: String): List<Int> = list(key).map { it.jsonPrimitive.int }
fun JsonObject.number(key: String): Double = getValue(key).jsonPrimitive.double
fun JsonObject.flag(key: String): Boolean = getValue(key).jsonPrimitive.boolean
fun JsonObject.instant(key: String): Instant? = get(key).orNull()?.let { Instant.ofEpochSecond(it.jsonPrimitive.long) }

/** Kotlin values in the form of the reference. */
fun toJson(value: Any?): JsonElement = when (value) {
    null -> JsonNull
    is JsonElement -> value
    is String -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    is Boolean -> JsonPrimitive(value)
    is Map<*, *> -> JsonObject(value.entries.associate { "${it.key}" to toJson(it.value) })
    is Iterable<*> -> JsonArray(value.map(::toJson))
    else -> error("Not a JSON value: ${value::class}")
}

/** Collects every difference of a section, so that one run shows them all. */
class Comparison(private val section: String) {
    private data class Difference(val case: String, val path: String, val expected: String, val actual: String)

    private val differences = mutableListOf<Difference>()
    private var cases = 0

    /** An exception of the Kotlin code is a difference of its case. */
    fun case(id: String, expected: JsonElement, actual: () -> Any?) {
        cases += 1
        val value = try {
            toJson(actual())
        } catch (error: Exception) {
            val place = error.stackTrace.firstOrNull { "takupoke" in it.className }
            add(id, "", expected, JsonPrimitive("threw $error at $place"))
            return
        }
        compare(id, "", expected, value)
    }

    /** Fails with the number of differing cases and one line for each of the first differences. */
    fun finish(minimumCases: Int = 1) {
        if (cases < minimumCases) fail("$section: only $cases cases")
        if (differences.isEmpty()) return
        val failed = differences.distinctBy { it.case }
        // One line for each different place first, then the rest.
        val kinds = differences.groupBy { it.path.replace(Regex("[0-9]+"), "#") }
        val shown = kinds.flatMap { (_, same) -> same.distinctBy { it.case }.take(4) }.take(40)
        val lines = shown.joinToString("\n") { "[${it.case}] ${it.path}: iOS=${it.expected} Android=${it.actual}" }
        val counts = kinds.entries.joinToString { (path, same) -> "$path x${same.size}" }
        fail("$section: ${failed.size} of $cases cases differ ($counts)\n$lines")
    }

    private fun add(case: String, path: String, expected: JsonElement?, actual: JsonElement?) {
        fun shown(value: JsonElement?) = value?.toString()?.take(300) ?: "(missing)"
        differences += Difference(case, path, shown(expected), shown(actual))
    }

    private fun compare(case: String, path: String, expected: JsonElement, actual: JsonElement) {
        when {
            expected is JsonObject && actual is JsonObject -> for (key in expected.keys + actual.keys) {
                val left = expected[key]
                val right = actual[key]
                if (left == null || right == null) add(case, "$path/$key", left, right) else compare(case, "$path/$key", left, right)
            }
            expected is JsonArray && actual is JsonArray ->
                if (expected.size != actual.size) add(case, "$path(size)", expected, actual)
                else expected.indices.forEach { compare(case, "$path/$it", expected[it], actual[it]) }
            !same(expected, actual) -> add(case, path, expected, actual)
        }
    }

    private fun same(expected: JsonElement, actual: JsonElement): Boolean {
        if (expected == actual) return true
        if (expected !is JsonPrimitive || actual !is JsonPrimitive || expected.isString || actual.isString) return false
        val left = expected.doubleOrNull ?: return false
        val right = actual.doubleOrNull ?: return false
        return abs(left - right) < 0.000_002
    }
}
