package jp.n624.takupoke.core.syllabus

import jp.n624.takupoke.core.changes.SchoolClassCatalog
import jp.n624.takupoke.core.common.storageJson
import jp.n624.takupoke.core.links.SyllabusLinkPolicy
import jp.n624.takupoke.core.syllabus.SyllabusScope.Needs
import java.net.URI
import java.time.Instant
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val emptyTable = SyllabusDepartmentData.Table(emptyList(), emptyList())

/** Made-up subjects only; no real subject names, codes or teachers. */
internal fun departmentSubject(
    code: String, name: String, grades: List<Int> = listOf(3), parameter: String = "subject_code", year: Int = 2032,
    teachers: List<String> = emptyList(), text: String = "",
) = SyllabusDepartmentData.Subject(
    code, parameter, year, name, "専門", "必修", grades, teachers, "履修単位", 2.0, "通年", "2", "講義", overview = text, method = text,
    notes = text, textbook = text, goals = text, plan = listOf(SyllabusDepartmentData.PlanRow("前期", "1stQ", "1週", text, text)),
    evaluation = emptyTable, rubric = emptyTable,
)

internal fun departmentData(vararg subjects: SyllabusDepartmentData.Subject, department: String = "37", year: Int = 2032) =
    SyllabusDepartmentData(3, 39, department, year, subjects.toList())

class SyllabusDepartmentTest {
    private fun library(vararg subjects: SyllabusDepartmentData.Subject, department: String = "37") = SyllabusLibrary(
        SavedSyllabusDepartment("S".repeat(43), Instant.EPOCH, departmentData(*subjects, department = department)),
    )

    private fun scope(classes: String, setting: String = "", year: Int = 2026): SyllabusScope {
        val names = classes.split("|")
        return SyllabusScope.of(names.first(), names.drop(1), setting, LocalDate.of(year, 4, 1))
    }

    private fun lesson(className: String, classes: String, setting: String = "", date: LocalDate = LocalDate.of(2026, 6, 1)): SyllabusScope {
        val names = classes.split("|")
        return SyllabusScope.forLesson(className, names.first(), names.drop(1), setting, date)
    }

    // region Department and grade

    @Test fun everyClassHasItsDepartmentAndGradeInEachSchoolYear() {
        for (year in 2025..2031) for (grade in 1..5) {
            val expected = if (year - grade + 1 >= 2026) listOf("49", "50", "51") else listOf("35", "36", "37")
            SchoolClassCatalog.departments.forEachIndexed { index, course ->
                assertEquals(SyllabusScope(expected[index], grade, year, null), scope("${grade}_$course", year = year))
            }
        }
        assertEquals(listOf("17", "18", "19"), SchoolClassCatalog.departments.map { scope("5_$it", year = 2022).departmentID })
        assertEquals(listOf("35", "36", "37"), SchoolClassCatalog.departments.map { scope("5_$it", year = 2023).departmentID })
        for (name in SchoolClassCatalog.selectable) {
            val found = scope(name)
            assertNotNull(found.grade, name)
            assertEquals(if (name in SchoolClassCatalog.firstYearHomerooms) Needs.department else null, found.needs, name)
            found.departmentID?.let { id -> assertTrue(SyllabusLinkPolicy.departments.any { it.id == id }, name) }
        }
    }

    @Test fun theAdvancedCourseFollowsTheEntryYear() {
        assertEquals("27", scope("AI_1", year = 2023).departmentID)
        assertEquals("38", scope("AI_1", year = 2024).departmentID)
        assertEquals("27", scope("AI_2", year = 2024).departmentID)
        assertEquals(SyllabusScope("38", 2, 2025, null), scope("AI_2", year = 2025))
    }

    @Test fun theSchoolYearChangesInApril() {
        fun on(date: LocalDate) = SyllabusScope.of("2_IT", emptyList(), "", date)
        assertEquals(SyllabusScope("37", 2, 2026, null), on(LocalDate.of(2027, 3, 31)))
        assertEquals(SyllabusScope("51", 2, 2027, null), on(LocalDate.of(2027, 4, 1)))
    }

    @Test fun theFirstYearNeedsTheAdditionalClassOrTheSetting() {
        assertEquals(SyllabusScope(null, 1, 2026, Needs.department), scope("1_2"))
        assertEquals(listOf("49", "50", "51"), SchoolClassCatalog.departments.map { scope("1_2|1_$it").departmentID })
        assertEquals(SyllabusScope("51", 1, 2026, null), scope("1_IT|1_2"))
        assertEquals(SyllabusScope("50", 1, 2026, null), scope("1_2", setting = "50"))
    }

    @Test fun theSettingComesFirstAndNeverDecidesTheGrade() {
        assertEquals(SyllabusScope("36", 3, 2026, null), scope("3_IT", setting = "36"))
        assertEquals("49", scope("1_2|1_IT", setting = "49").departmentID)
        assertEquals(SyllabusScope("37", null, 2026, Needs.primaryClass), scope("", setting = "37"))
        // A stored value that Settings does not offer is no choice.
        assertEquals("37", scope("3_IT", setting = "999").departmentID)
    }

    @Test fun aDepartmentOfTheOtherCourseHasNoGradeOfTheClass() {
        for ((name, setting) in listOf("1_2" to "38", "2_IT" to "38", "2_IT" to "27", "AI_1" to "51", "AI_2" to "37")) {
            val grade = SyllabusLookup.grade(name)
            assertEquals(SyllabusScope(setting, grade, 2026, null, gradeInDepartment = null), scope(name, setting), "$name $setting")
            assertEquals(scope(name, setting), lesson(name, name, setting), "$name $setting")
        }
        assertEquals(2, scope("AI_2").gradeInDepartment)
        assertEquals(2, scope("2_IT", setting = "49").gradeInDepartment)
    }

    @Test fun withoutAClassNothingIsGuessed() {
        for (name in listOf("", "unknown", "6_IT", "3_X")) {
            val found = scope(name)
            assertNull(found.departmentID, name)
            assertEquals(Needs.primaryClass, found.needs, name)
        }
    }

    @Test fun aLessonFollowsTheSameRulesWithItsOwnClassAndDate() {
        assertEquals("51", lesson("1_2", "1_2|1_IT").departmentID)
        assertEquals("51", lesson("1_IT", "1_2|1_IT").departmentID)
        assertEquals("36", lesson("3_IT", "3_IT", setting = "36").departmentID)
        // Another class is not explained by the user's own one.
        assertEquals("35", lesson("3_CN", "3_IT").departmentID)
        assertNull(lesson("1_3", "1_2|1_IT").departmentID)
        assertEquals(2025, lesson("3_IT", "3_IT", date = LocalDate.of(2026, 3, 31)).schoolYear)
    }

    // endregion
    // region Format

    private val json = """
        {"schemaVersion":3,"schoolId":39,"departmentId":"37","openingYear":2032,"futureTop":{"a":1},"subjects":[
         {"subjectCode":"F001","linkParameter":"subject_id","linkYear":2031,"name":"架空科目A","category":"専門","requirement":"選択",
          "grades":[3],"teachers":["架空教員A"],"creditType":"学修単位","credits":1.5,"term":"前期","weeklyHours":"","classFormat":"講義",
          "overview":"架空の概要\n二行目","method":"","notes":"","textbook":"","goals":"","futureField":["架空"],
          "plan":[{"term":"前期","quarter":"1stQ","week":"1週","content":"架空の内容","goal":"","futureCell":1}],
          "evaluation":{"columns":["試験","","試験"],"rows":[{"name":"割合","values":["60","","40"]}]},
          "rubric":{"columns":[],"rows":[]}}]}
    """.trimIndent()

    private fun decode(text: String) = SyllabusDepartmentData.decode(text.encodeToByteArray())

    @Test fun unknownFieldsAreIgnoredAndTheRestIsKeptAsWritten() {
        val decoded = decode(json)
        val found = decoded.subjects.single()
        assertEquals(1.5, found.credits)
        assertEquals("架空の概要\n二行目", found.overview)
        assertEquals(listOf("試験", "", "試験"), found.evaluation.columns)
        assertEquals(listOf("60", "", "40"), found.evaluation.rows.single().values)
        assertEquals(emptyList(), found.alteredFields)
        assertEquals(listOf("notes"), decode(json.replace("\"notes\":\"\"", "\"notes\":\"\",\"alteredFields\":[\"notes\"]"))
            .subjects.single().alteredFields)
        val saved = storageJson.encodeToString(SyllabusDepartmentData.serializer(), decoded)
        assertFalse("future" in saved)
        assertEquals(decoded, storageJson.decodeFromString(SyllabusDepartmentData.serializer(), saved))
        val library = SyllabusLibrary(SavedSyllabusDepartment("S".repeat(43), Instant.EPOCH, decoded))
        assertEquals(
            URI("https://syllabus.kosen-k.go.jp/Pages/PublicSyllabus?school_id=39&department_id=37&subject_id=F001&year=2031&lang=ja"),
            library.entries.single().url,
        )
    }

    @Test fun malformedDataIsRefused() {
        val sample = departmentSubject("F001", "架空科目A")
        departmentData(sample).validated()
        departmentData().validated()
        val table = SyllabusDepartmentData.Table(emptyList(), List(501) { SyllabusDepartmentData.Row("架空", emptyList()) })
        val invalid = listOf(
            departmentData().copy(schemaVersion = 2), departmentData().copy(schemaVersion = 4), departmentData().copy(schoolId = 0),
            departmentData(department = "ab"), departmentData(department = "1234567"), departmentData(department = ""),
            departmentData(year = 1800), departmentData(sample.copy(subjectCode = "../x")), departmentData(sample.copy(name = "")),
            departmentData(sample.copy(name = " 架空科目A")), departmentData(sample.copy(name = "架".repeat(201))),
            departmentData(sample.copy(linkParameter = "subject")), departmentData(sample.copy(linkYear = 1800)),
            departmentData(sample.copy(grades = emptyList())), departmentData(sample.copy(grades = listOf(6))),
            departmentData(sample.copy(grades = listOf(3, 2))), departmentData(sample.copy(teachers = listOf(""))),
            departmentData(sample.copy(credits = -1.0)), departmentData(sample.copy(credits = Double.NaN)),
            departmentData(sample.copy(plan = List(501) { sample.plan.single() })), departmentData(sample.copy(rubric = table)),
            departmentData(*Array(2001) { departmentSubject("F$it", "架空科目A") }),
        )
        invalid.forEachIndexed { index, value -> assertFailsWith<SyllabusError>("$index") { value.validated() } }
        for (text in listOf("{", "{}", json.replace("\"openingYear\":2032,", ""), json.replace("\"goals\":\"\",", ""))) {
            assertFailsWith<SyllabusError> { decode(text) }
        }
        assertFailsWith<SyllabusError> { SyllabusDepartmentData.decode(ByteArray(4 * 1024 * 1024 + 1) { ' '.code.toByte() }) }
    }

    // endregion
    // region Library

    private fun codes(entries: List<SyllabusEntry>) = entries.map { it.subject.subjectCode }

    @Test fun gradesAndSubjectsKeepTheOrderOfThePublicList() {
        val library = library(
            departmentSubject("F4", "架空科目D", listOf(4, 5)), departmentSubject("F2", "架空科目B", listOf(2)),
            departmentSubject("F5", "架空科目E", listOf(5)), departmentSubject("F5", "架空科目E", listOf(5)),
        )
        assertEquals(listOf(2, 4, 5), library.grades)
        assertEquals(listOf("F4", "F5"), codes(library.entries(5)))
        // The user's grade can be missing in the chosen department.
        assertEquals(emptyList(), library.entries(1))
        assertEquals(3, library.entries.map { it.id }.distinct().size)
        assertEquals(3, library.entries.size)
    }

    @Test fun searchFindsOnlySubjectNamesInEveryGrade() {
        val library = library(
            departmentSubject("F1", "架空の応用", listOf(5)), departmentSubject("F2", "応用架空", listOf(2)),
            departmentSubject("F3", "架空ゼミ", listOf(3), teachers = listOf("応用教員"), text = "やさしい応用"),
        )
        // The start of a name comes first, like a link.
        assertEquals(listOf("F2", "F1"), codes(library.search("応用")))
        assertEquals(listOf("F3"), codes(library.search(" ｾﾞﾐ ")))
        assertEquals(listOf("F3"), codes(library.search("zemi")))
        for (query in listOf("応用教員", "やさしい", "前期", "存在しない語", "", "  ")) assertEquals(emptyList(), library.search(query), query)
    }

    @Test fun lessonsMatchLikeTheSubjectList() {
        val library = library(
            departmentSubject("A", "架空科目Ⅰ"), departmentSubject("B", "架空体育", listOf(2)), departmentSubject("C", "架空体育"),
            departmentSubject("D", "架空芸術（音楽）"), departmentSubject("E", "架空芸術（美術）"), departmentSubject("F", "架空芸術（書道）"),
        )
        fun match(subject: String, className: String = "3_IT") = SyllabusLookup.match(subject, className, library)
        fun code(match: SyllabusLessonMatch) = assertIs<SyllabusLessonMatch.Subject>(match).entry.subject.subjectCode
        fun labels(match: SyllabusLessonMatch) = assertIs<SyllabusLessonMatch.Candidates>(match).candidates.map { it.label }
        assertEquals("A", code(match(" 架空科目Ⅰ ")))
        assertEquals("C", code(match("架空体育")))
        assertEquals("B", code(match("架空体育", "2_IT")))
        assertEquals(
            listOf("架空体育（2年生・2032年度・科目コード B）", "架空体育（3年生・2032年度・科目コード C）"), labels(match("架空体育", "unknown")),
        )
        assertEquals(listOf("架空芸術（音楽）", "架空芸術（美術）", "架空芸術（書道）"), labels(match("架空芸術")))
        assertEquals(listOf("架空芸術（美術）", "架空芸術（書道）"), labels(match("架空芸術（美術・書道）")))
        val list = SyllabusLessonMatch.SubjectList(
            URI("https://syllabus.kosen-k.go.jp/Pages/PublicSubjects?school_id=39&department_id=37&year=2032&lang=ja"),
        )
        assertEquals(list, match("架空活動"))
        assertEquals(list, match(""))
    }

    @Test fun theAdvancedCourseNamesItsOwnGrades() {
        val library = library(
            departmentSubject("A", "架空特論", listOf(1)), departmentSubject("B", "架空特論", listOf(1, 2), "subject_id"), department = "38",
        )
        val match = assertIs<SyllabusLessonMatch.Candidates>(SyllabusLookup.match("架空特論", "AI_1", library))
        assertEquals(
            listOf("架空特論（専1・2032年度・科目コード A）", "架空特論（専1、専2・2032年度・科目ID B）"), match.candidates.map { it.label },
        )
    }

    @Test fun aLessonPrefersNoGradeOfTheOtherCourse() {
        for ((department, own, other) in listOf(Triple("38", "AI_1", "1_2"), Triple("27", "AI_1", "1_2"), Triple("51", "1_2", "AI_1"))) {
            val library = library(
                departmentSubject("A", "架空科目", listOf(1)), departmentSubject("B", "架空科目", listOf(2)), department = department,
            )
            val found = assertIs<SyllabusLessonMatch.Subject>(SyllabusLookup.match("架空科目", own, library))
            assertEquals("A", found.entry.subject.subjectCode, department)
            val both = assertIs<SyllabusLessonMatch.Candidates>(SyllabusLookup.match("架空科目", other, library))
            assertEquals(listOf("A", "B"), codes(both.candidates.map { it.entry }), department)
        }
    }

    // endregion
}
