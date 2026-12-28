package jp.n624.takupoke.core.syllabus

import kotlinx.serialization.json.Json
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Made-up subjects only; no real subject names, codes or teachers. */
class SyllabusTests {
    private fun subject(
        code: String, name: String, grades: List<Int> = listOf(3), parameter: String = "subject_code", year: Int = 2030,
    ) = SyllabusData.Subject(code, parameter, name, "専門", "必修", grades, listOf("1Q", "3Q"), year, emptyList())

    private fun data(vararg subjects: SyllabusData.Subject, department: String = "37", openingYear: Int = 2032) =
        SyllabusData(2, 39, listOf(SyllabusData.Department(department, openingYear, subjects.toList())))

    private fun destination(
        name: String, data: SyllabusData?, className: String = "3_IT", department: String = "37", year: Int = 2032,
    ) = SyllabusLookup.destination(name, className, department, year, data)

    private fun url(code: String, parameter: String = "subject_code", year: Int = 2030, department: String = "37") = URI(
        "https://syllabus.kosen-k.go.jp/Pages/PublicSyllabus?school_id=39&department_id=$department" +
            "&$parameter=$code&year=$year&lang=ja",
    )

    private fun list(department: String = "37", year: Int = 2032) = SyllabusDestination.SubjectList(
        URI("https://syllabus.kosen-k.go.jp/Pages/PublicSubjects?school_id=39&department_id=$department&year=$year&lang=ja"),
    )

    private fun names(destination: SyllabusDestination) =
        (destination as? SyllabusDestination.Candidates)?.candidates?.map { it.name }.orEmpty()

    @Test fun exactSubjectUsesCodeParameterAndLinkYear() {
        val syllabus = data(subject("9001", "架空科目Ⅰ"), subject("9002", "架空演習", parameter = "subject_id", year = 2029))
        assertEquals(SyllabusDestination.Subject(url("9001")), destination("架空科目Ⅰ", syllabus))
        // Width and compatibility forms are compared as the mapping rules compare them.
        assertEquals(SyllabusDestination.Subject(url("9001")), destination(" 架空科目Ⅰ ", syllabus))
        assertEquals(SyllabusDestination.Subject(url("9002", "subject_id", 2029)), destination("架空演習", syllabus))
        assertTrue(SyllabusLookup.allowed(url("9001")))
        assertTrue(SyllabusLookup.allowed(list().url))
    }

    @Test fun gradeSelectsAmongSameNamedSubjects() {
        val syllabus = data(
            subject("9101", "架空体育", grades = listOf(2), year = 2031), subject("9102", "架空体育", grades = listOf(3)),
        )
        assertEquals(SyllabusDestination.Subject(url("9102")), destination("架空体育", syllabus))
        assertEquals(SyllabusDestination.Subject(url("9101", year = 2031)), destination("架空体育", syllabus, "2_IT"))
        // A class without a known grade sees both; a subject listed only for another grade is still found.
        val both = destination("架空体育", syllabus, "unknown")
        assertEquals(2, names(both).size)
        assertEquals(both, destination("架空体育", syllabus, "5_IT"))
    }

    @Test fun identicalNamesShowGradeYearAndDistinctSubjectIdentifiers() {
        val syllabus = data(
            subject("A", "架空科目", grades = listOf(2), year = 2031),
            subject("B", "架空科目"), subject("C", "架空科目"), subject("C", "架空科目", parameter = "subject_id"),
            subject("C", "架空科目"),
        )
        val choices = (destination("架空科目", syllabus, "5_X") as SyllabusDestination.Candidates).candidates
        assertEquals(listOf(url("A", year = 2031), url("B"), url("C"), url("C", "subject_id")), choices.map { it.url })
        assertEquals(
            listOf(
                "架空科目（2年生・2031年度・科目コード A）", "架空科目（3年生・2030年度・科目コード B）",
                "架空科目（3年生・2030年度・科目コード C）", "架空科目（3年生・2030年度・科目ID C）",
            ),
            choices.map { it.label },
        )
    }

    @Test fun electivesListEveryOptionOrTheNamedOnes() {
        val syllabus = data(
            subject("9201", "架空芸術（音楽）", listOf(1)), subject("9202", "架空芸術（美術）", listOf(1)),
            subject("9203", "架空芸術（書道）", listOf(1)), subject("9204", "架空芸術論", listOf(1)), department = "51",
        )
        fun open(name: String) = destination(name, syllabus, "1_2", "51")
        assertEquals(listOf("架空芸術（音楽）", "架空芸術（美術）", "架空芸術（書道）"), names(open("架空芸術")))
        assertEquals(listOf("架空芸術（美術）", "架空芸術（書道）"), names(open("架空芸術（美術・書道）")))
        assertEquals(SyllabusDestination.Subject(url("9201", department = "51")), open("架空芸術（音楽）"))
        // One remaining option opens directly.
        assertEquals(SyllabusDestination.Subject(url("9203", department = "51")), open("架空芸術（書道・工芸）"))
    }

    @Test fun unknownSubjectsOpenTheSubjectListAndMissingDataGuidesToTheDownload() {
        val syllabus = data(subject("9001", "架空科目Ⅰ"))
        assertEquals(list(), destination("架空活動", syllabus))
        assertEquals(list(), destination("", syllabus))
        // Without the data no subject can be said not to match.
        assertEquals(SyllabusDestination.NeedsData(list().url), destination("架空科目Ⅰ", null))
        assertEquals(SyllabusDestination.NeedsDepartment, destination("架空科目Ⅰ", null, department = ""))
        assertEquals(list(year = 2033), destination("架空科目Ⅰ", syllabus, year = 2033))
        // Another department in the settings has no data here.
        assertEquals(list(department = "36"), destination("架空科目Ⅰ", syllabus, department = "36"))
    }

    @Test fun noDepartmentGuidesToSettings() {
        assertEquals(SyllabusDestination.NeedsDepartment, destination("架空科目Ⅰ", data(), department = ""))
        assertEquals(SyllabusDestination.NeedsDepartment, destination("架空科目Ⅰ", data(), department = "999"))
    }

    @Test fun gradesOfClasses() {
        assertEquals(3, SyllabusLookup.grade("3_IT"))
        assertEquals(1, SyllabusLookup.grade("1_2"))
        assertEquals(2, SyllabusLookup.grade("AI_2"))
        for (name in listOf("AI_3", "6_IT", "IT", "3_", "_IT")) assertNull(SyllabusLookup.grade(name), name)
    }

    @Test fun validationRejectsMalformedData() {
        val valid = data(subject("9001", "架空科目Ⅰ"))
        valid.validated()
        val invalid = listOf(
            data(subject("9001", "架空科目Ⅰ", grades = emptyList())),
            data(subject("9001", "架空科目Ⅰ", grades = listOf(6))),
            data(subject("9001", "架空科目Ⅰ", grades = listOf(3, 2))),
            data(subject("9001", "架空科目Ⅰ", parameter = "subject")),
            data(subject("../x", "架空科目Ⅰ")),
            data(subject("9001", " 架空科目Ⅰ")),
            data(subject("9001", "架空科目Ⅰ", year = 1800)),
            data(subject("9001", "架空科目Ⅰ"), department = "ab"),
            data(subject("9001", "架空科目Ⅰ").copy(quarters = listOf("3Q", "1Q"))),
            data(subject("9001", "架空科目Ⅰ").copy(quarters = listOf("5Q"))),
            SyllabusData(1, 39, emptyList()),
            SyllabusData(2, 39, valid.departments + valid.departments),
        )
        for (value in invalid) assertFailsWith<SyllabusError>(value.toString()) { value.validated() }
        val sample = subject("9001", "架空科目Ⅰ")
        for (teachers in listOf(
            listOf(""), listOf(" 架空"), listOf("架空\n教員"), listOf("架".repeat(81)),
            listOf("架空甲", "架空甲"), List(31) { "架空$it" },
        )) assertFailsWith<SyllabusError> { data(sample.copy(teachers = teachers)).validated() }
        data(sample.copy(teachers = List(30) { "架空$it" })).validated()
        // The singular field is still unknown.
        val json = """{"schemaVersion":2,"schoolId":39,"departments":[{"departmentId":"37","openingYear":2032,"subjects":[
            {"subjectCode":"9001","linkParameter":"subject_code","name":"架空科目Ⅰ","category":"専門","requirement":"必修",
            "grades":[3],"quarters":["1Q"],"linkYear":2030,"teachers":["架空甲","架空乙"],"teacher":"架空教員"}]}]}"""
        val decoded = SyllabusData.decode(json.encodeToByteArray())
        assertEquals(listOf("架空甲", "架空乙"), decoded.departments.single().subjects.single().teachers)
        assertFailsWith<SyllabusError> { SyllabusData.decode(json.replace("teachers", "missing").encodeToByteArray()) }
        assertFalse("架空教員" in Json.encodeToString(SyllabusData.serializer(), decoded))
        assertFailsWith<SyllabusError> { SyllabusData.decode("{}".encodeToByteArray()) }
    }

    @Test fun onlySyllabusPagesAreAllowed() {
        for (text in listOf(
            "http://syllabus.kosen-k.go.jp/Pages/PublicSyllabus", "https://example.invalid/Pages/PublicSyllabus",
            "https://syllabus.kosen-k.go.jp/Pages/Other", "https://user@syllabus.kosen-k.go.jp/Pages/PublicSyllabus",
            "https://syllabus.kosen-k.go.jp:444/Pages/PublicSubjects",
        )) assertFalse(SyllabusLookup.allowed(URI(text)), text)
    }

    @Test fun sameNameCandidatesRemainDistinctByCodeOrByLinkYear() {
        for ((secondCode, year) in listOf("9102" to 2030, "9101" to 2031)) {
            val syllabus = data(subject("9101", "架空体育", listOf(2)), subject(secondCode, "架空体育", listOf(3), year = year))
            val choices = (destination("架空体育", syllabus, "unknown") as SyllabusDestination.Candidates).candidates
            assertEquals(listOf(url("9101"), url(secondCode, year = year)), choices.map { it.url })
            assertEquals(listOf("架空体育（2年生・2030年度・科目コード 9101）",
                "架空体育（3年生・${year}年度・科目コード $secondCode）"), choices.map { it.label })
        }
    }
}
