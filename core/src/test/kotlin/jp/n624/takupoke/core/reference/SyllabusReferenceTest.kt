package jp.n624.takupoke.core.reference

import java.net.URI
import jp.n624.takupoke.core.links.LinkItem
import jp.n624.takupoke.core.links.SyllabusLinkPolicy
import jp.n624.takupoke.core.syllabus.SyllabusData
import jp.n624.takupoke.core.syllabus.SyllabusDestination
import jp.n624.takupoke.core.syllabus.SyllabusError
import jp.n624.takupoke.core.syllabus.SyllabusLookup
import kotlin.test.Test
import kotlinx.serialization.json.jsonObject

class SyllabusReferenceTest {
    private val reference = Reference.load("syllabus").jsonObject
    private val data by lazy { SyllabusData.decode(reference.getValue("data").toString().encodeToByteArray()) }

    @Test
    fun destinationsMatchIos() {
        val comparison = Comparison("syllabus destinations")
        for (case in cases("lookups")) {
            val (subject, className, department) = listOf("subject", "class", "department").map(case::text)
            val year = case.int("year")
            comparison.case("'$subject' $className $department $year", case.getValue("expected")) {
                json(SyllabusLookup.destination(subject, className, department, year, data))
            }
        }
        for (case in cases("without")) comparison.case("no data '${case.text("department")}'", case.getValue("expected")) {
            json(SyllabusLookup.destination("架空科目Ⅰ", "3_IT", case.text("department"), 2032, null))
        }
        comparison.finish(minimumCases = 603)
    }

    @Test
    fun acceptedFilesMatchIos() {
        val comparison = Comparison("syllabus validation")
        for ((index, case) in cases("validation").withIndex()) comparison.case("file $index ${case["file"]}", case.getValue("valid")) {
            try {
                SyllabusData.decode(case.getValue("file").toString().encodeToByteArray())
                true
            } catch (_: SyllabusError) {
                false
            }
        }
        comparison.finish(minimumCases = 38)
    }

    @Test
    fun linksMatchIos() {
        val comparison = Comparison("syllabus links")
        for (case in cases("links")) {
            val (id, href, department) = listOf("id", "href", "department").map(case::text)
            val year = case.int("year")
            comparison.case("$id $href '$department' $year", case.getValue("expected")) {
                val item = LinkItem(
                    id = id, categoryId = "fictional", label = "架空シラバス", href = href, color = "sky", visible = true, sortOrder = 0,
                    recommended = false, recommendationOrder = 0, searchAliases = emptyList(), searchTerms = "架空",
                )
                SyllabusLinkPolicy.resolve(item, URI(href), department, year).toString()
            }
        }
        for (case in cases("pages")) comparison.case(case.text("url"), case.getValue("allowed")) {
            SyllabusLookup.allowed(URI(case.text("url")))
        }
        for (case in cases("grades")) comparison.case("class '${case.text("class")}'", case.getValue("grade")) {
            SyllabusLookup.grade(case.text("class"))
        }
        comparison.case("departments", reference.getValue("departments")) {
            SyllabusLinkPolicy.departments.map { mapOf("id" to it.id, "name" to it.name) }
        }
        comparison.finish(minimumCases = 173)
    }

    private fun cases(key: String) = reference.getValue(key).objects()

    private fun json(value: SyllabusDestination): Any = when (value) {
        is SyllabusDestination.Subject -> mapOf("kind" to "Subject", "urls" to listOf("${value.url}"))
        is SyllabusDestination.Candidates -> mapOf(
            "kind" to "Candidates", "urls" to value.candidates.map { "${it.url}" }, "names" to value.candidates.map { it.name },
        )
        is SyllabusDestination.SubjectList -> mapOf("kind" to "SubjectList", "urls" to listOf("${value.url}"))
        is SyllabusDestination.NeedsData -> mapOf("kind" to "NeedsData", "urls" to listOf("${value.url}"))
        SyllabusDestination.NeedsDepartment -> mapOf("kind" to "NeedsDepartment", "urls" to emptyList<String>())
    }
}
