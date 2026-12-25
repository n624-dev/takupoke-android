package jp.n624.takupoke.core.mapping

import jp.n624.takupoke.core.changes.ChangeAnalysis
import jp.n624.takupoke.core.common.SchoolDate
import jp.n624.takupoke.core.common.schoolWeekday
import jp.n624.takupoke.core.common.schoolYear
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.pdf.PDFAnalysis
import jp.n624.takupoke.core.pdf.PDFLesson
import jp.n624.takupoke.core.special.TimetableLessonNames
import jp.n624.takupoke.core.timetable.TimetableDaySchedule
import jp.n624.takupoke.core.timetable.TimetableSchedule.GridBlock.Content
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal fun fictionalTimetable(lessons: List<PDFLesson>, schoolYear: Int = 2032, term: String = "前期") = PDFAnalysis(
    kind = MaterialKind.timetable, sourceDigest = "fictional", sourceName = "fictional.pdf", parsedAt = Instant.now(),
    schoolYear = schoolYear, term = term, lessons = lessons, events = emptyList(), notices = emptyList(),
)

class MappingRulesTest {
    @Test fun exactSubjectSpellingResolvesContextDespiteAnotherWidthEquivalentAlias() {
        val rules = rules(
            listOf(name("架空科目A", "架空正式科目A", "3_IT"), name("架空科目Ａ", "架空別科目A", "3_IT"), name("架空科目A", "架空共通科目A")),
            contexts = listOf(context("架空姓", "架空正式教員A", "架空正式科目A", "3_IT", 2032)),
        )
        assertEquals("架空正式科目A", rules.canonicalSubject("架空科目A", "3_IT"))
        assertEquals("架空別科目A", rules.canonicalSubject("架空科目Ａ", "3_IT"))
        assertNull(rules.canonicalSubject("架空科目𝔸", "3_IT"))
        assertEquals("架空共通科目A", rules.canonicalSubject("架空科目A", "2_IT"))
        val source = "架空科目A（架空姓）"
        assertEquals(TimetableLessonNames("架空科目A", "架空姓"), rules.separatingChangeField(source, "3_IT", 2032))
        assertEquals("", rules.separatingChangeField(source, "3_IT", 2033).teacher)
    }

    @Test fun explicitOrdinarySubjectIsNeverHiddenByAnOmittedInternationalPrefix() {
        for (classes in listOf(emptyArray(), arrayOf("2_IT"))) {
            val international = name("留 架空科目A", "架空留学生科目A", "2_IT", international = true)
            val rules = rules(listOf(name("架空科目A", "架空一般科目A", *classes), international))
            assertEquals(classes.isEmpty(), rules.isInternationalStudentSubject("架空科目A", "2_IT"))
            assertTrue(rules.isInternationalStudentSubject("留 架空科目A", "2_IT"))
            assertFalse(rules.isInternationalStudentSubject("架空科目A", "3_IT"))
        }
    }

    @Test fun largeMappingKeepsOnlyRawRulesInStorage() {
        val original = rules((0..<9_990).map { name("架空略号$it", "架空正式名称$it") } + name("架空対象Ａ", "架空正式対象A"))
        val stored = Json.encodeToString(MappingRules.serializer(), original)
        assertEquals(setOf("subjects", "teachers", "rooms", "teacherContexts"), Json.parseToJsonElement(stored).jsonObject.keys)
        val reopened = Json.decodeFromString(MappingRules.serializer(), stored)
        assertEquals(original, reopened)
        assertEquals("架空正式対象A", reopened.canonicalSubject("架空対象A", "3_IT"))
        assertEquals("架空正式名称9989", reopened.canonicalSubject("架空略号9989", "3_IT"))
    }

    @Test fun conditionalTeacherUsesExactThenUniqueWidthMatchWithinItsContext() {
        val subject = name("留 架空正式科目A", "架空正式科目A", "2_IT", international = true)
        val context = context("架空姓Ａ", "架空正式教員A", "架空正式科目A", "2_IT", 2032)
        val source = "架空正式科目A(架空姓A)"
        val rules = rules(listOf(subject), contexts = listOf(context))
        assertEquals("架空姓A", rules.separatingChangeField(source, "2_IT", 2032).teacher)
        assertTrue(rules.isInternationalStudentChangeField(source, "2_IT", 2032))
        assertFalse(rules.isInternationalStudentChangeField(source, "2_IT", 2033))
        val other = context("架空姓A", "架空別教員B", "架空正式科目A", "2_IT", 2032)
        val ambiguous = rules(listOf(subject), contexts = listOf(context, other))
        assertEquals("架空別教員B", ambiguous.presenting(fictionalChange(source, className = "2_IT")).after.detailTeacher)
        assertEquals("", ambiguous.separatingChangeField("架空正式科目A(架空姓𝔸)", "2_IT", 2032).teacher)
    }

    @Test fun contextualInternationalChangesUseTheirOwnClassAndSchoolYear() {
        class Case(val date: String, val className: String, val subject: String, val hidden: Boolean)

        val rules = rules(
            listOf(name("留 架空正式科目A", "架空正式科目A", "2_IT", "3_IT", international = true)),
            contexts = listOf(context("架空教員A", "架空正式教員A", "架空正式科目A", "2_IT", 2032)),
        )
        val match = { subject: String, className: String, year: Int? -> rules.isInternationalStudentChangeField(subject, className, year) }
        for (case in listOf(
            Case("2033-03-07", "2_IT", "架空正式科目A（架空教員A）", true),
            Case("2033-04-04", "2_IT", "架空正式科目A（架空教員A）", false),
            Case("2032-04-05", "3_IT", "架空正式科目A（架空教員A）", false),
            Case("2032-04-05", "2_IT", "架空正式科目A（架空未確認教員B）", false),
            Case("2032-04-05", "2_IT", "架空正式科目A", true),
        )) {
            val day = assertNotNull(SchoolDate(iso8601 = case.date))
            val row = fictionalChange(case.subject, className = case.className, date = case.date, note = "補講")
            val lesson = fictionalLesson(case.className, "架空一般科目A", weekday = day.schoolWeekday)
            val changes = ChangeAnalysis(
                sourceDigest = "fictional", sourceName = "fictional.xlsx", defaultYear = 2032, parsedAt = Instant.now(), records = listOf(row),
            )
            val timetable = fictionalTimetable(listOf(lesson), day.schoolYear, if (day.monthValue < 4) "後期" else "前期")
            val schedule = TimetableDaySchedule(timetable, changes, null, emptyList(), includesChanges = true)
            val shown = schedule.blocks(day, case.className, international = false, match).first().content
            if (case.hidden) assertEquals(lesson, assertIs<Content.Normal>(shown).lesson)
            else assertEquals(row, assertIs<Content.Change>(shown).change)
            val included = schedule.blocks(day, case.className, international = true, match).first().content
            assertEquals(row, assertIs<Content.Change>(included).change)
        }
        // A room change written 「科目：教室」 still hides an international-student lesson.
        assertTrue(rules.isInternationalStudentChangeField("架空正式科目A：架空教室B", "2_IT", 2032))
    }

    private fun standardRules(
        teachers: List<Row> = listOf(name("架空教員A", "架空正式教員A"), name("架空教員B", "架空正式教員B")),
        contexts: List<Row> = emptyList(),
    ) = rules(
        listOf(name("架空略科A", "架空正式科目A")), teachers,
        listOf(name("架空室A", "架空正式教室A"), name("架空室B", "架空正式教室B"), name("雨天時(架空室B)", "雨天時：架空正式教室B")), contexts,
    )

    @Test fun widthVariantsMatchButAmbiguousNamesStayUnresolved() {
        val rules = rules(
            listOf(name("架空科目A", "架空共通科目A"), name("架空科目Ａ", "架空専用科目A", "4_XY")),
            rooms = listOf(name("架空室A", "架空正式教室A"), name("架空室Ａ", "架空別教室A")),
        )
        // The class-specific rule precedes the exact general one.
        assertEquals("架空専用科目A", rules.applying(TimetableLessonNames("架空科目A"), "4_XY").detailSubject)
        assertEquals("架空共通科目A", rules.applying(TimetableLessonNames("架空科目A"), "3_XY").detailSubject)
        assertEquals("架空正式教室A", rules.applying(TimetableLessonNames("", room = "架空室A"), "4_XY").detailRoom)
        assertNull(rules.applying(TimetableLessonNames("", room = " 架空室Ａ "), "4_XY").roomFullName)
    }

    @Test fun listsMapMembersAndKeepSeparatorsAndUnknownNames() {
        val rules = standardRules()
        val source = TimetableLessonNames("架空略科A", "架空未登録A, 架空教員B , ,架空教員A", "架空室A，雨天時（架空室B）、架空室A（架空室B,注記）")
        val names = rules.applying(source, "4_XY")
        assertEquals("架空未登録A, 架空正式教員B , ,架空正式教員A", names.detailTeacher)
        assertEquals("架空正式教室A，雨天時：架空正式教室B、架空室A（架空室B,注記）", names.detailRoom)
        assertEquals(source.teacher, names.teacher)
        val whole = standardRules(teachers = listOf(name("架空教員A,架空教員B", "架空合同担当A"), name("架空教員A", "架空正式教員A")))
        assertEquals("架空合同担当A", whole.applying(TimetableLessonNames("", "架空教員A,架空教員B"), "4_XY").detailTeacher)
    }

    @Test fun changeSuffixRequiresAllMembersToHaveOneConfirmedRole() {
        val rules = standardRules()
        val presented = rules.presenting(fictionalChange("架空科目X（分野A）（架空教員A,架空教員B）（架空室A，架空室B）")).after
        assertEquals("架空科目X（分野A）", presented.subject)
        assertEquals("架空正式教員A,架空正式教員B", presented.detailTeacher)
        assertEquals("架空正式教室A，架空正式教室B", presented.detailRoom)
        for (suffix in listOf("架空教員A,架空未登録A", "架空教員A,架空室A", "架空教員A,", "分野A,分野B")) {
            assertEquals("架空科目X（$suffix）", rules.presenting(fictionalChange("架空科目X（$suffix）")).after.subject)
        }
    }

    @Test fun contextualTeacherAndConfirmedRoomSeparateInEitherSuffixOrder() {
        val context = context("架空姓", "架空正式教員C", "架空正式科目A", "3_IT", 2032)
        val mapping = standardRules(contexts = listOf(context))
        for (source in listOf("架空略科A(架空姓)(架空室A)", "架空略科A（架空室A）（架空姓）")) {
            assertEquals(TimetableLessonNames("架空略科A", "架空姓", "架空室A"), mapping.separatingChangeField(source, "3_IT", 2032))
            assertEquals("架空正式教員C", mapping.presenting(fictionalChange(source, className = "3_IT")).after.detailTeacher)
            assertEquals("", mapping.separatingChangeField(source, "3_IT", 2033).teacher)
            assertEquals("", mapping.separatingChangeField(source, "2_IT", 2032).teacher)
        }
        val ambiguous = standardRules(contexts = listOf(context, context + mapOf("fullName" to "架空別教員D")))
        assertEquals("", ambiguous.separatingChangeField("架空略科A(架空室A)(架空姓)", "3_IT", 2032).teacher)
    }

    @Test fun roomChangesReadBothWrittenFormsAndKeepTheLesson() {
        val mapping = standardRules()
        for ((source, expected) in listOf(
            "架空科目A：架空教室B" to TimetableLessonNames("架空科目A", room = "架空教室B"),
            "架空科目A(架空教員C)（架空教室B）" to TimetableLessonNames("架空科目A", "架空教員C", "架空教室B"),
            // One parenthesis: the name data decides, and an unknown name is the room.
            "架空科目A（架空教員A）" to TimetableLessonNames("架空科目A", "架空教員A"),
            "架空科目A（架空未登録X）" to TimetableLessonNames("架空科目A", room = "架空未登録X"),
            "架空科目A" to TimetableLessonNames("架空科目A"),
        )) assertEquals(expected, mapping.separatingRoomChange(source))
        val change = fictionalChange("架空科目A：架空室B", kind = "教室変更")
        val base = ChangeBaseCandidate(TimetableLessonNames("架空科目A", "架空教員A", "架空室A"), ChangeBaseCandidate.Source.regular)
        val comparison = ChangeComparison(change, mapping.presenting(change), mapOf(1 to listOf(base)))
        assertEquals(listOf("架空科目A", "架空教員A", "架空正式教室B"), comparison.groups.single().pairs.map { it.after })
        assertEquals("教室変更　架空科目A　教室：架空正式教室B", comparison.summary)
        assertEquals("架空科目A：架空室B", mapping.presenting(change.copy(changeKind = "変更")).after.subject)
    }
}
