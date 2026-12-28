package jp.n624.takupoke.core.timetable

import java.time.Instant
import java.time.LocalDate
import jp.n624.takupoke.core.changes.ChangeAnalysis
import jp.n624.takupoke.core.changes.ScheduleChange
import jp.n624.takupoke.core.countdown.CountdownClassSelection
import jp.n624.takupoke.core.home.HomeSchedule
import jp.n624.takupoke.core.mapping.MappingRule
import jp.n624.takupoke.core.mapping.MappingRules
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.pdf.PDFAnalysis
import jp.n624.takupoke.core.pdf.PDFLesson
import jp.n624.takupoke.core.special.SpecialScheduleAnalysis
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.special.SpecialScheduleLesson
import jp.n624.takupoke.core.special.TimetableLessonNames
import jp.n624.takupoke.core.timetable.TimetableSchedule.GridBlock.Content
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ArtElectiveTest {
    private val day = LocalDate.parse("2032-04-05")
    private val name = "1_1"
    private val classes = listOf(name, "1_IT", "2_IT")
    private val chosen = LessonVisibility(ArtElective.art, classes)

    private fun lesson(subject: String, cls: String = name) =
        PDFLesson(cls, 1, 1, TimetableLessonNames(subject), "", 1)

    private fun change(before: String, after: String) =
        ScheduleChange(day.toString(), name, "1", before, after, "", "", "", "", "")

    private fun special(subject: String, period: Int = 1) =
        SpecialScheduleLesson(day.toString(), name, period, period, period, null, listOf(subject, "架空教員", "架空室"), 1)

    @Test fun onlyTheElectiveNamesOptions() {
        assertEquals(emptyList(), ArtElective.options("芸術"))
        assertEquals(emptyList(), ArtElective.options("芸術：架空室"))
        assertEquals(emptyList(), ArtElective.options("芸術（架空教員）"))
        assertEquals(emptyList(), ArtElective.options("芸術（音楽・架空教員）"))
        assertEquals(listOf(ArtElective.music), ArtElective.options("芸術(音楽)"))
        for (separator in listOf("・", "、", "，", "／")) {
            assertEquals(listOf(ArtElective.art, ArtElective.calligraphy), ArtElective.options(" 芸 術（美術${separator}書道）（架空教員）"))
        }
        for (subject in listOf("芸術概論", "架空科目", "音楽", "")) assertNull(ArtElective.options(subject))
        assertTrue(ArtElective.applies("1_CN"))
        for (cls in listOf("AI_1", "1_AI", "2_CN", "")) assertFalse(ArtElective.applies(cls))
    }

    @Test fun savedChoiceOnlyAffectsOwnFirstYearClasses() {
        assertNull(ArtElective.fromRawValue("架空"))
        assertNull(ArtElective.fromRawValue(""))
        assertEquals(ArtElective.calligraphy, ArtElective.fromRawValue("書道"))
        assertEquals(ArtElective.art, chosen.artFor("1_IT"))
        assertNull(chosen.artFor("2_IT"))
        assertTrue(chosen.shows(lesson("芸術（書道）", "1_ES")))
        assertFalse(chosen.shows(lesson("芸術（書道）", "1_IT")))
        for (visibility in listOf(LessonVisibility(), LessonVisibility(ArtElective.music, listOf("2_IT", "AI_1")))) {
            assertNull(visibility.artRevision)
            assertTrue(visibility.shows(lesson("芸術（書道）")))
            assertTrue(visibility.shows(special("芸術（書道）")))
            assertTrue(visibility.shows(change("芸術（書道）", "")))
        }
        val selection = CountdownClassSelection(classes, false)
        assertNotEquals(selection.scope, selection.copy(art = ArtElective.art).scope)
        val older = selection.copy(classes = listOf("2_IT"))
        assertEquals(older.scope, older.copy(art = ArtElective.art).scope)
    }

    @Test fun hideOnlyRowsEntirelyForOtherOptions() {
        for (subject in listOf("芸術（美術）", "芸術（美術・書道）", "芸術", "架空科目")) {
            assertTrue(chosen.shows(lesson(subject)))
            assertTrue(chosen.shows(special(subject)))
        }
        assertTrue(LessonVisibility(ArtElective.calligraphy, classes).shows(special("芸術（美術・書道）")))
        assertFalse(chosen.shows(lesson("芸術（書道）")))
        assertFalse(chosen.shows(special("芸術（音楽・書道）")))
        assertFalse(chosen.shows(change("芸術（音楽）", "")))
        assertFalse(chosen.shows(change("", "芸術（音楽）")))
        assertFalse(chosen.shows(change("芸術（音楽）", "芸術（書道）")))
        assertFalse(chosen.shows(change("芸術（音楽）", "休講").copy(note = "休講")))
        assertTrue(chosen.shows(change("芸術（音楽）", "架空科目")))
        assertTrue(chosen.shows(change("芸術（音楽）", "芸術")))
        assertTrue(chosen.shows(change("", "")))
    }

    @Test fun printedAndFullNamesBothIdentifyElectives() {
        val rules = MappingRules(listOf(MappingRule("架空略称", "芸術（音楽）")), emptyList(), emptyList())
        val visibility = LessonVisibility(ArtElective.art, classes, rules)
        assertFalse(visibility.shows(lesson("架空略称")))
        assertFalse(visibility.shows(special("架空略称")))
        assertFalse(visibility.shows(change("架空略称", "")))
        assertFalse(chosen.shows(lesson("架空").copy(names = TimetableLessonNames("架空", subjectFullName = "芸術（音楽）"))))
        assertTrue(visibility.shows(change("架空略称", "架空科目")))
    }

    @Test fun hiddenChangeLeavesSharedLessonAndHomeShowsOnlyTheChosenNames() {
        val shared = lesson("芸術").copy(names = TimetableLessonNames("芸術", "架空甲・架空乙・架空丙", "a・b・c"))
        val timetable = PDFAnalysis(
            kind = MaterialKind.timetable, sourceDigest = "fictional", sourceName = "fictional.pdf", parsedAt = Instant.EPOCH,
            schoolYear = 2032, term = "前期", lessons = listOf(shared), events = emptyList(), notices = emptyList(),
        )
        val music = change("芸術（音楽）", "芸術（音楽）")
        val changes = ChangeAnalysis(
            sourceDigest = "fictional", sourceName = "fictional.xlsx", defaultYear = 2032, parsedAt = Instant.EPOCH, records = listOf(music),
        )
        val all = TimetableDaySchedule(timetable, changes, null, emptyList(), true)
        assertIs<Content.Change>(all.blocks(day, name, false).single().content)
        assertEquals("芸術（音楽・美術・書道）", TimetablePresentation(all, null).names(shared).subject)
        val schedule = TimetableDaySchedule(timetable, changes, null, emptyList(), true, sourceIndex = all.sourceIndex, visibility = chosen)
        val rules = MappingRules(emptyList(), listOf(MappingRule("架空乙", "架空教員乙")), listOf(MappingRule("b", "架空室乙")))
        val presentation = TimetablePresentation(schedule, rules)
        val home = HomeSchedule(presentation, day, listOf(name), false)
        val block = home.groups.single().blocks.single()
        assertIs<Content.Normal>(block.content)
        val names = home.names(block)
        assertEquals(listOf("芸術（美術）", "架空乙", "b"), listOf(names.subject, names.teacher, names.room))
        assertEquals(listOf("架空教員乙", "架空室乙"), listOf(names.detailTeacher, names.detailRoom))
        assertTrue(presentation.changeSelection(change("", "架空科目"), classes).relatedChanges.isEmpty())
        assertIs<Content.Change>(all.blocks(day, name, false).single().content)
    }

    @Test fun weekendWithOnlyAnotherElectiveDisappears() {
        val saturday = day.plusDays(5)
        val music = change("", "芸術（音楽）").copy(changeDate = saturday.toString(), note = "補講")
        val changes = ChangeAnalysis(
            sourceDigest = "fictional", sourceName = "fictional.xlsx", defaultYear = 2032, parsedAt = Instant.EPOCH, records = listOf(music),
        )
        fun days(visibility: LessonVisibility) =
            TimetableSchedule.displayedDays(day, listOf(name), null, changes, null, true, false, visibility = visibility)
        assertTrue(saturday in days(LessonVisibility()))
        assertFalse(saturday in days(chosen))
        assertTrue(saturday in days(LessonVisibility(ArtElective.art, listOf("1_IT"))))
    }

    @Test fun alignedFieldsUseTheListedOrderAndUnalignedFieldsStayIntact() {
        val names = TimetableLessonNames(
            "芸術（書道・美術）", "架空丙（甲・乙）／架空乙", "共通室",
            teacherFullName = "架空担当丙・架空担当乙", roomFullName = "架空共通室",
        )
        val source = lesson(names.subject).copy(names = names)
        val selected = MappingRules.empty.lessonNames(source, chosen)
        assertEquals(listOf("芸術（美術）", "架空乙", "共通室"), listOf(selected.subject, selected.teacher, selected.room))
        assertEquals("架空担当乙", selected.detailTeacher)
        assertEquals("架空共通室", selected.detailRoom)
        val other = MappingRules.empty.lessonNames(source.copy(className = "1_ES"), chosen)
        assertEquals(names.subject, other.subject)
        assertEquals(names.teacher, other.teacher)
        assertEquals(names.teacherFullName, other.detailTeacher)
    }

    @Test fun examsAndReturnsFollowTheSameChoiceEvenWithInternationalLessonsEnabled() {
        val subjects = listOf("芸術（音楽）", "芸術（美術）", "架空科目")
        for (kind in SpecialScheduleKind.entries) {
            val source = SpecialScheduleAnalysis(
                kind = kind, sourceDigest = "fictional", sourceName = "fictional.pdf", parsedAt = Instant.EPOCH, schoolYear = 2032,
                coveredDates = listOf(day.toString()), coveredClasses = listOf(name), periodTimes = emptyMap(),
                lessons = subjects.mapIndexed { index, subject -> special(subject, index + 1) },
            )
            val all = TimetableDaySchedule(null, null, null, listOf(source), true)
            val own = TimetableDaySchedule(null, null, null, listOf(source), true, visibility = chosen)
            assertEquals(listOf(1, 2, 3), all.blocks(day, name, false).map { it.startPeriod })
            assertEquals(listOf(2, 3), own.blocks(day, name, true).map { it.startPeriod })
            if (kind == SpecialScheduleKind.exam) {
                assertEquals(subjects, all.examSubjects(day, listOf(name), false))
                assertEquals(subjects.drop(1), own.examSubjects(day, listOf(name), false))
            } else {
                assertTrue(own.examSubjects(day, listOf(name), false).isEmpty())
            }
        }
    }
}
