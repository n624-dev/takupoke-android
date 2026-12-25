package jp.n624.takupoke.core.reference

import jp.n624.takupoke.core.common.MainColor
import jp.n624.takupoke.core.links.LinkSearch
import jp.n624.takupoke.core.special.TimetableDisplayText
import kotlin.test.Test
import kotlinx.serialization.json.jsonObject

/** Kana, link search and the theme colors. */
class TextReferenceTest {
    private val reference = Reference.load("small").jsonObject

    @Test
    fun displayTextMatchesIos() {
        val comparison = Comparison("text")
        for (case in reference.getValue("text").objects()) comparison.case(case.text("source"), case) {
            val source = case.text("source")
            mapOf(
                "source" to source, "continuous" to TimetableDisplayText.continuous(source),
                "kana" to TimetableDisplayText.kana(source), "compact" to TimetableDisplayText.halfwidthKana(source),
            )
        }
        comparison.finish(minimumCases = 5)
    }

    @Test
    fun linkSearchMatchesIos() {
        val comparison = Comparison("search")
        for (case in reference.getValue("search").objects()) comparison.case(case.text("query"), case) {
            val query = case.text("query")
            val terms = case.text("terms")
            mapOf(
                "query" to query, "terms" to terms, "score" to LinkSearch.score(terms, query),
                "normalize" to LinkSearch.normalize(query), "romaji" to LinkSearch.romaji(query),
            )
        }
        comparison.finish(minimumCases = 9)
    }

    @Test
    fun colorsMatchIos() {
        val comparison = Comparison("colors")
        comparison.case("colors", reference.getValue("colors")) {
            MainColor.entries.map { mapOf("key" to it.rawValue, "label" to it.title) }
        }
        comparison.finish()
    }
}
