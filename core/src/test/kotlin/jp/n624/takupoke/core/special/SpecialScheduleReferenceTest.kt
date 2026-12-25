package jp.n624.takupoke.core.special

import jp.n624.takupoke.core.pdf.PDFPageLayout
import jp.n624.takupoke.core.pdf.PDFParseError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Results of the iOS source for made-up pages, replayed with the same drawing commands. */
class SpecialScheduleReferenceTest {
    private val reference = Json.parseToJsonElement(
        requireNotNull(javaClass.getResource("/special/ios-special-parity.json")).readText(),
    ).jsonObject

    @Test
    fun parserMatchesIos() {
        val cases = reference.getValue("specialPdf").jsonArray.map { it.jsonObject }
        assertTrue(cases.size > 50)
        for (case in cases) {
            val id = case.text("id")
            val expected = case.getValue("expected").jsonObject
            val pages = case.getValue("pages").jsonArray.map { page(it.jsonObject) }
            val kind = SpecialScheduleKind.valueOf(requireNotNull(case.text("kind")))
            val result = try {
                SpecialScheduleParser.parse(pages, kind, digest = "fictional", name = "fictional.pdf")
            } catch (error: PDFParseError) {
                assertEquals(expected.text("error"), error.stage?.diagnosticCode, id)
                continue
            }
            assertEquals(null, expected.text("error"), id)
            assertEquals(expected.texts("dates"), result.coveredDates, id)
            assertEquals(expected.texts("classes"), result.coveredClasses, id)
            assertEquals(expected.text("dedicated"), result.dedicatedTimeDate, id)
            assertEquals(expected.times("times"), result.periodTimes.mapKeys { "${it.key}" }, id)
            assertEquals(expected.times("consecutive"), result.consecutiveTimes, id)
            assertEquals(expected.getValue("lessons").jsonArray.map { lesson(it.jsonObject) }, result.lessons, id)
        }
    }

    @Test
    fun displayTextMatchesIos() {
        for (case in reference.getValue("text").jsonArray.map { it.jsonObject }) {
            val source = requireNotNull(case.text("source"))
            assertEquals(case.text("kana"), TimetableDisplayText.kana(source))
            assertEquals(case.text("continuous"), TimetableDisplayText.continuous(source))
            assertEquals(case.text("compact"), TimetableDisplayText.halfwidthKana(source))
        }
    }

    private fun page(json: JsonObject): PDFPageLayout {
        val drawing = SpecialDrawing(ordered = json.getValue("ordered").jsonPrimitive.boolean)
        val glyphHeight = json.getValue("glyphHeight").jsonPrimitive.double
        for (command in requireNotNull(json.text("draw")).split("\n")) {
            val fields = command.split("\t")
            if (fields[0] == "L") {
                val (x1, y1, x2, y2) = fields.drop(1).map { it.toDouble() }
                drawing.rule(x1, y1, x2, y2)
            } else {
                drawing.write(fields[1], fields[2].toDouble(), fields[3].toDouble(), fields[4].toDouble(), glyphHeight)
            }
        }
        return drawing.page(json.getValue("width").jsonPrimitive.double, json.getValue("height").jsonPrimitive.double)
    }

    private fun lesson(json: JsonObject): SpecialScheduleLesson {
        fun number(key: String) = json.getValue(key).jsonPrimitive.int
        return SpecialScheduleLesson(
            date = requireNotNull(json.text("date")), className = requireNotNull(json.text("className")),
            period = number("period"), spanStart = number("spanStart"), spanEnd = number("spanEnd"),
            timeRange = json.text("time")?.let(::iosRange), lines = json.texts("lines"), page = number("page"),
            sourceClassName = json.text("source"),
        )
    }

    /** The reference file writes the range mark in its fullwidth form. */
    private fun iosRange(value: String) = value.replace("～", "〜")

    private fun JsonObject.text(key: String): String? =
        get(key)?.takeUnless { it is JsonNull }?.jsonPrimitive?.contentOrNull

    private fun JsonObject.texts(key: String) = getValue(key).jsonArray.map { it.jsonPrimitive.content }

    private fun JsonObject.times(key: String) =
        getValue(key).jsonObject.mapValues { iosRange(it.value.jsonPrimitive.content) }
}
