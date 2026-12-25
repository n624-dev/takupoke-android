package jp.n624.takupoke.core.mapping

import jp.n624.takupoke.core.special.TimetableLessonNames
import jp.n624.takupoke.core.timetable.TimetableDaySchedule
import jp.n624.takupoke.core.timetable.TimetablePresentation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MappingPackageTest {
    @Test fun validatedPackageAppliesExactRulesWithoutChangingSourceNames() {
        val rules = decodePackage(mappingPackage()).rules
        val source = TimetableLessonNames("架空略科A", "架空教員A", "架空室A")
        val generic = rules.applying(source, "3_XY")
        val specific = rules.applying(source, "4_XY")
        assertEquals("架空略科A", generic.cellSubject)
        assertEquals("架空正式科目A", generic.detailSubject)
        assertEquals("架空専用科目A", specific.detailSubject)
        assertEquals("架空正式教員A", specific.detailTeacher)
        assertEquals("架空正式教室A", specific.detailRoom)
        assertEquals("架空正式教室B", rules.applying(TimetableLessonNames("", room = "留 架空室B"), "4_XY").detailRoom)
    }

    @Test fun invalidPackagesAreRejected() {
        val duplicates = listOf(name("架空略科A", "架空正式科目A", "4_XY"), name("架空略科A", "架空別名A", "4_XY"))
        val invalid = listOf(
            mappingPackage(corruptDigest = true), mappingPackage(extraEntry = true), mappingPackage(subjects = duplicates),
            mappingPackage(manifestChanges = mapOf("schemaVersion" to 3)), mappingPackage(manifestChanges = mapOf("schemaVersion" to 2)),
            mappingPackage(manifestChanges = mapOf("publishedAt" to "2032-02-30T00:00:00Z")),
            mappingPackage(manifestChanges = mapOf("unexpected" to 1)),
            mappingPackage(subjects = listOf(name(" 架空略科A", "架空正式科目A"))),
            mappingPackage(subjects = listOf(name("架空略科A", "架空正式科目A", international = true))),
            mappingPackage().let { it.copyOf(it.size / 2) }, "fictional".encodeToByteArray(), ByteArray(0),
        )
        invalid.forEachIndexed { index, zip -> assertFailsWith<MappingError.InvalidPackage>("$index") { decodePackage(zip) } }
        assertFailsWith<MappingError.InvalidPackage> { decodePackage(mappingPackage(), version = "v2") }
    }

    @Test fun internationalStudentMarkerAlsoMatchesUnmarkedSubjectInMappedClass() {
        val subjects = listOf(name("留 架空科目A", "架空正式科目A", "4_XY", international = true), name("架空科目B", "架空正式科目B"))
        val rules = decodePackage(mappingPackage(subjects)).rules
        assertTrue(rules.isInternationalStudentSubject("留 架空科目A", "4_XY"))
        assertTrue(rules.isInternationalStudentSubject("架空科目A", "4_XY"))
        assertFalse(rules.isInternationalStudentSubject("架空科目A", "3_XY"))
        assertFalse(rules.isInternationalStudentSubject("架空科目B", "4_XY"))
        assertFalse(rules.isInternationalStudentSubject("架空科目C", "4_XY"))
    }

    @Test fun contextualTeacherSplitsOnlyMatchingYearClassAndSubject() {
        val saved = decodePackage(
            mappingPackage(teacherContexts = listOf(context("架空姓", "架空正式教員B", "架空正式科目A", "3_IT", 2032))),
        )
        assertEquals(2, saved.schemaVersion)
        val source = fictionalChange("架空略科A（架空姓）", className = "3_IT")
        assertEquals("架空正式教員B", saved.rules.presenting(source).after.detailTeacher)
        for (unrelated in listOf(
            source.copy(changeDate = "2033-10-01"), source.copy(className = "3_CN"), source.copy(afterSubject = "架空別科目（架空姓）"),
        )) {
            assertEquals(unrelated.afterSubject, saved.rules.presenting(unrelated).after.cellSubject)
        }
    }

    @Test fun changeShortSubjectUsesOnlyOneAliasFromSameClass() {
        val rules = decodePackage(mappingPackage()).rules
        val change = fictionalChange("架空正式科目A（架空教員A）", className = "3_IT")
        assertEquals("架空略科A", rules.shortSubject(change, listOf(fictionalLesson("3_IT", "架空略科A"), fictionalLesson("3_CN", "架空略科B"))))
        assertNull(rules.shortSubject(change, listOf(fictionalLesson("3_CN", "架空略科A"))))
        val two = decodePackage(mappingPackage(listOf(name("架空略科A", "架空正式科目A"), name("架空略科B", "架空正式科目A")))).rules
        assertNull(two.shortSubject(change, listOf(fictionalLesson("3_IT", "架空略科A"), fictionalLesson("3_IT", "架空略科B"))))
    }

    @Test fun listSelectionResolvesExplicitAndInferredSubjects() {
        val lesson = fictionalLesson("4_XY", "架空略科A")
        val schedule = TimetableDaySchedule(fictionalTimetable(listOf(lesson)), null, null, emptyList(), includesChanges = true)
        val presentation = TimetablePresentation(schedule, decodePackage(mappingPackage()).rules)
        val inferred = presentation.changeSelection(fictionalChange("架空未登録B", date = "2032-04-05"), listOf("4_XY"))
        assertEquals("変更　架空専用科目A → 架空未登録B", inferred.comparison.summary)
        assertEquals(ChangeComparison.Part("架空未登録B", emphasized = true), inferred.comparison.summaryParts.last())
        assertEquals(ChangeBaseCandidate.Source.regular, inferred.comparison.groups.first().pairs.first().source)
        val explicit = presentation.changeSelection(
            fictionalChange("架空専用科目A", before = "架空略科A", date = "2032-04-05"), listOf("4_XY"),
        )
        assertEquals("変更　架空専用科目A", explicit.comparison.summary)
        assertNull(explicit.comparison.groups.first().pairs.first().source)
    }
}
