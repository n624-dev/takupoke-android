package jp.n624.takupoke.android.testing

import jp.n624.takupoke.core.common.HttpResponse
import jp.n624.takupoke.core.common.schoolYear
import jp.n624.takupoke.core.links.SyllabusLinkPolicy
import kotlinx.serialization.json.JsonArrayBuilder
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * The made-up syllabus of every department, as the API delivers it. Its subjects A to E are those of the other
 * syllabus data and of the timetable of [SampleData.mainClass], which is in department [classDepartment].
 */
object SampleSyllabus {
    const val classDepartment = "35"

    /** Every field filled, with cells of several lines. Its notes differ from the original. */
    const val full = "9001"

    /** Nothing but what every subject has, and an overview. */
    const val sparse = "9002"

    /** Its overview, plan and evaluation differ from the original. */
    const val altered = "9003"

    /** Its textbook and plan are empty here but not in the original. */
    const val emptied = "9004"

    /** Two electives of the lesson 「架空演習2」 on Tuesdays. */
    val electives = listOf("9011" to "架空演習2（美術）", "9012" to "架空演習2（書道）")

    /** For the third and the first year; "リンク" finds the first one and the links. */
    const val thirdYear = "9021"
    const val thirdYearName = "架空リンク演習"
    const val firstYear = "9031"

    /** A subject whose name tells the department. */
    fun ownName(departmentID: String) = "架空学科科目$departmentID"
    const val own = "9041"

    fun url(departmentID: String) = "${SampleData.API}/v3/syllabus/$departmentID"

    /** Each school year and each set of grades is another revision. */
    fun ScriptedNetwork.addSyllabusDepartments(
        ids: List<String> = SyllabusLinkPolicy.departments.map { it.id },
        year: Int = SampleData.today.schoolYear,
        grades: Set<Int> = setOf(1, 2, 3),
    ) {
        for (id in ids) {
            val body = json(id, year, grades)
            val revision = SampleData.revision("v3syllabus$id-$year-${grades.sorted().joinToString("")}")
            val headers = mapOf("X-Syllabus-Year" to "$year", "Cache-Control" to "no-cache")
            answer("${url(id)}/revision", ByteArray(0), "\"$revision\"", headers)
            answer(
                url(id), body, "\"${SampleData.hash(body)}\"",
                headers + mapOf("Content-Type" to "application/json", "X-Syllabus-Revision" to revision),
            )
        }
    }

    /** Nothing is distributed, as before the first syllabus of a school year. */
    fun ScriptedNetwork.removeSyllabusDepartments(ids: List<String> = SyllabusLinkPolicy.departments.map { it.id }) {
        for (id in ids) for (url in listOf(url(id), "${url(id)}/revision")) {
            answer(url) { HttpResponse(404, mapOf("Cache-Control" to "no-cache")) }
        }
    }

    private fun json(id: String, year: Int, grades: Set<Int>): ByteArray = buildJsonObject {
        put("schemaVersion", 3)
        put("schoolId", 39)
        put("departmentId", id)
        put("openingYear", year)
        putJsonArray("subjects") {
            if (2 in grades) {
                for (weekday in 1..5) subject("900$weekday", SampleData.subject(weekday), 2, year)
                for ((code, name) in electives) subject(code, name, 2, year, category = "架空一般", requirement = "選択")
                subject(own, ownName(id), 2, year)
            }
            if (3 in grades) subject(thirdYear, thirdYearName, 3, year)
            if (1 in grades) subject(firstYear, "架空一年科目", 1, year)
        }
    }.toString().encodeToByteArray()

    private fun JsonArrayBuilder.subject(
        code: String, name: String, grade: Int, year: Int, category: String = "架空専門", requirement: String = "必修",
    ) = addJsonObject {
        val filled = code != sparse
        fun text(field: String, value: String) = put(field, if (filled) value else "")
        put("subjectCode", code)
        put("linkParameter", "subject_code")
        put("linkYear", year)
        put("name", name)
        put("category", category)
        put("requirement", requirement)
        putJsonArray("grades") { add(grade) }
        putJsonArray("teachers") { if (filled) add("架空教員 花子") }
        put("creditType", "履修単位")
        put("credits", 2)
        put("term", "通年")
        text("weeklyHours", "前期:2 後期:2")
        text("classFormat", "講義")
        put("overview", "架空の概要です。\n二つ目の段落です。")
        text("method", "架空の進め方です。")
        text("notes", "架空の注意点です。")
        put("textbook", if (filled && code != emptied) "架空の教科書" else "")
        text("goals", "1. 架空の目標\n2. 架空の応用")
        putJsonArray("plan") {
            if (filled && code != emptied) for (week in 1..30) addJsonObject {
                put("term", if (week <= 15) "前期" else "後期")
                put("quarter", "${(week - 1) * 4 / 30 + 1}Q")
                put("week", "${(week - 1) % 15 + 1}週")
                put("content", if (week == 1) "架空の内容1\n架空の内容の続き" else "架空の内容$week")
                put("goal", if (week == 8) "" else "架空の到達点$week")
            }
        }
        putJsonObject("evaluation") {
            if (filled) table(
                listOf("試験", "課題", "", "合計"),
                "架空の評価割合" to listOf("80", "20", "", "100"),
                "架空の基礎能力" to listOf("50", "10", "", "60"),
            ) else table(emptyList())
        }
        putJsonObject("rubric") {
            if (filled) table(
                listOf("理想的な到達レベル", "標準的な到達レベル", "未到達レベル"),
                "架空の評価項目" to listOf(
                    "架空の応用問題を自分の言葉で説明しながら解くことができる。\n別の解き方も示すことができる。",
                    "架空の基本問題を解くことができる。",
                    "架空の基本問題を解くことができない。",
                ),
            ) else table(emptyList())
        }
        putJsonArray("alteredFields") {
            when (code) {
                full -> listOf("notes")
                altered -> listOf("overview", "plan", "evaluation")
                emptied -> listOf("textbook", "plan")
                else -> emptyList()
            }.forEach { add(it) }
        }
    }

    private fun JsonObjectBuilder.table(columns: List<String>, vararg rows: Pair<String, List<String>>) {
        putJsonArray("columns") { columns.forEach { add(it) } }
        putJsonArray("rows") {
            for ((name, values) in rows) addJsonObject {
                put("name", name)
                putJsonArray("values") { values.forEach { add(it) } }
            }
        }
    }
}
