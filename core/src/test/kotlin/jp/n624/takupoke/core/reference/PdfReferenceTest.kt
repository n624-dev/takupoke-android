package jp.n624.takupoke.core.reference

import jp.n624.takupoke.core.common.iso8601
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.pdf.PDFPageLayout
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.pdf.PDFSchoolParser
import jp.n624.takupoke.core.special.SpecialScheduleAnalysis
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.special.SpecialScheduleParser
import jp.n624.takupoke.core.timetable.TimetableDaySchedule
import kotlin.test.Test
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject

/** The ordinary timetable parser, and the cards and times that follow from parsed special timetables. */
class PdfReferenceTest {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

    @Test
    fun timetablePagesMatchIos() {
        val comparison = Comparison("pdf")
        for (case in Reference.cases("pdf")) comparison.case(case.text("id"), case.getValue("expected")) {
            val pages = json.decodeFromJsonElement<List<PDFPageLayout>>(case.getValue("pages"))
            try {
                val parsed = PDFSchoolParser.parse(pages, MaterialKind.timetable, digest = "fictional", name = "fictional.pdf")
                mapOf(
                    "schoolYear" to parsed.schoolYear, "term" to parsed.term,
                    "lessons" to JsonArray(parsed.lessons.map { json.encodeToJsonElement(it) }),
                )
            } catch (error: PDFParseError) {
                mapOf("error" to error.stage?.diagnosticCode)
            }
        }
        comparison.finish(minimumCases = 9)
    }

    /** The parser itself is compared in SpecialScheduleReferenceTest. */
    @Test
    fun specialCardsMatchIos() {
        val comparison = Comparison("special cards")
        val file = requireNotNull(javaClass.getResource("/special/ios-special-parity.json")).readText()
        for (case in json.parseToJsonElement(file).jsonObject.getValue("specialPdf").objects()) {
            val expected = case.obj("expected")
            if ("error" in expected) continue
            comparison.case(case.text("id"), expected.getValue("cards")) {
                val pages = case.getValue("pages").objects().map(Reference::page)
                val kind = SpecialScheduleKind.valueOf(case.text("kind"))
                cards(SpecialScheduleParser.parse(pages, kind, digest = "fictional", name = "fictional.pdf"))
            }
        }
        comparison.finish(minimumCases = 20)
    }

    private fun cards(analysis: SpecialScheduleAnalysis): Any {
        val schedule = TimetableDaySchedule(null, null, null, listOf(analysis), includesChanges = true)
        return analysis.coveredDates.map(::day).flatMap { day ->
            analysis.lessons.map { it.className }.distinct().sorted().flatMap { name ->
                schedule.blocks(day, name, international = true).map { block ->
                    mapOf(
                        "date" to day.iso8601, "className" to name, "start" to block.startPeriod, "end" to block.endPeriod,
                        "time" to Reference.clock(schedule.cardTime(block, day, name)),
                        "active" to schedule.activityMinuteRanges(block, day, name).map { listOf(it.first, it.last + 1) }.sortedBy { it[0] },
                    )
                }
            }
        }
    }
}
