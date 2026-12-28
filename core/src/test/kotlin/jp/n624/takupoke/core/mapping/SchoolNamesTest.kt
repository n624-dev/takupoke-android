package jp.n624.takupoke.core.mapping

import jp.n624.takupoke.core.mapping.SchoolNames.ChangeField
import jp.n624.takupoke.core.mapping.SchoolNames.Input
import jp.n624.takupoke.core.mapping.SchoolNames.Lesson
import jp.n624.takupoke.core.pdf.PDFLesson
import jp.n624.takupoke.core.pdf.RoomLegend
import jp.n624.takupoke.core.pdf.RoomLegend.Elective
import jp.n624.takupoke.core.pdf.RoomLegend.Room
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.special.TimetableLessonNames
import jp.n624.takupoke.core.syllabus.SyllabusData
import jp.n624.takupoke.core.timetable.ArtElective
import jp.n624.takupoke.core.timetable.LessonVisibility
import jp.n624.takupoke.core.timetable.lessonNames
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class SchoolNamesTest {
    private fun subject(name: String, vararg teachers: String, grade: Int = 2) = SyllabusData.Subject(
        "F" + name.hashCode(), "subject_code", name, "架空", "必修", listOf(grade), listOf("1Q"), 2026, teachers.toList(),
    )

    private fun syllabus(vararg subjects: SyllabusData.Subject, department: String = "35", year: Int = 2026) =
        SyllabusData(2, 1, listOf(SyllabusData.Department(department, year, subjects.toList()))).validated()

    private fun SchoolNames.shown(lesson: Lesson, special: SpecialScheduleKind? = null): List<String> {
        val source = TimetableLessonNames(lesson.subject, lesson.teacher, lesson.room)
        val names = rules.applying(source, lesson.className, special)
        return listOf(names.detailSubject, names.detailTeacher, names.detailRoom)
    }

    @Test fun abbreviationsMatchWithinTheClassAndSubject() {
        val lessons = listOf(Lesson("2_CN", "架電工", "模擬", "架A"), Lesson("2_CN", "架空回路1", "試", "架A・不B"))
        val names = SchoolNames(Input(2026, lessons, RoomLegend(listOf(Room("架A", "架空教室A", "架空棟1階"))),
            syllabus = syllabus(subject("架空電子工学", "模擬　一郎"), subject("架空電子回路Ⅰ", "試験　花子（ハナ）"),
                subject("架空化学", "模擬　二郎"))))
        assertEquals(listOf("架空電子工学", "模擬　一郎", "架空教室A（架空棟1階）"), names.shown(lessons[0]))
        assertEquals(listOf("架空電子回路Ⅰ", "試験　花子（ハナ）", "架空教室A（架空棟1階）・不B"), names.shown(lessons[1]))
    }

    @Test fun ambiguousUnknownWrongDepartmentGradeAndYearStayPrinted() {
        val rows = listOf(Lesson("2_CN", "架空実験", "模擬", "架9"), Lesson("2_CN", "未登録科目", "不明", "不明室"),
            Lesson("2_ES", "架空化学"), Lesson("2_CN", "架電工"), Lesson("2_CN", "架空化学実験", "模擬"))
        val data = syllabus(subject("架空化学実験", "模擬　一郎", "模擬　二郎"), subject("架空物理実験", "模擬　三郎"),
            subject("架空電子工学", grade = 3), subject("架空化学"))
        for (source in listOf(data, null, syllabus(subject("架空電子工学"), year = 2025))) {
            val names = SchoolNames(Input(2026, rows, syllabus = source))
            for (lesson in rows) assertEquals(listOf(lesson.subject, lesson.teacher, lesson.room), names.shown(lesson))
        }
    }

    @Test fun onlySubjectTeachersExpandButOtherSurnamesSeparateChangeFields() {
        val other = Lesson("2_CN", "架空化学", "模擬")
        val several = Lesson("2_CN", "架空物理", "試験・模擬")
        val commas = several.copy(teacher = "試験、見本")
        val source = "架空化学（模擬）"
        val names = SchoolNames(Input(2026, listOf(other, several, commas), changes = listOf(ChangeField("2_CN", source)),
            syllabus = syllabus(subject("架空化学", "見本　三郎"), subject("架空物理", "試験　花子", "見本　三郎"),
                subject("架空電子工学", "模擬　一郎"))))
        assertEquals("模擬", names.shown(other)[1])
        assertEquals("試験　花子・模擬", names.shown(several)[1])
        assertEquals("試験　花子、見本　三郎", names.shown(commas)[1])
        assertEquals(TimetableLessonNames("架空化学", "模擬"), names.rules.separatingChangeField(source, "2_CN", 2026))
        assertEquals("模擬　一郎", names.shown(other.copy(subject = "架空電子工学"))[1])
    }

    @Test fun generalSeminarAndFirstYearSuffixUseOnlyEligibleSubjects() {
        val rows = listOf(Lesson("4_CN", "工学セミナー"), Lesson("4_CN", "特別セミナー"))
        val names = SchoolNames(Input(2026, rows, syllabus = syllabus(subject("架空通信セミナー", grade = 4), subject("架空化学", grade = 4))))
        assertEquals(listOf("架空通信セミナー", "特別セミナー"), rows.map { names.shown(it).first() })
        val first = Lesson("1_ES", "架空基礎ES")
        val data = syllabus(subject("架空基礎", grade = 1), department = "51")
        assertEquals("架空基礎", SchoolNames(Input(2026, listOf(first), syllabus = data)).shown(first).first())
    }

    @Test fun ordinaryRoomsDoNotBecomeElectiveRoomsByCountAlone() {
        val legend = RoomLegend(listOf(Room("架A", "架空室A"), Room("架B", "架空室B"), Room("架C", "架空室C"),
            Room("重", "架空室D", "甲棟"), Room("重", "架空室D", "乙棟"), Room("架A・架B・架C", "架空別室")),
            listOf(Elective("音楽", "架空音楽室"), Elective("美術", "架空美術室"), Elective("書道", "架空書道室")))
        val rows = listOf("架A・架B・架C", "音・美・書", "架A・美・架C", "重", "架A／ 架B，雨天時（架C,注記）")
            .map { Lesson("2_CN", "架空化学", room = it) }
        val names = SchoolNames(Input(2026, rows, legend))
        assertEquals(listOf("架空室A・架空室B・架空室C", "架空音楽室・架空美術室・架空書道室", "架空室A・架空美術室・架空室C", "重",
            "架空室A／ 架空室B，雨天時（架C,注記）"), rows.map { names.shown(it)[2] })
    }

    @Test fun aPlainArtCellTakesTeachersAndRoomsInTheOrderOfTheLegend() {
        val cell = TimetableLessonNames("芸術", "模擬・試験・見本", "美・書・音")
        val lesson = PDFLesson("1_ES", 1, 1, cell, "", 1)
        val legend = RoomLegend(emptyList(), listOf(Elective("美術", "架空美術室"), Elective("書道", "架空書道室"), Elective("音楽", "架空音楽室")))
        val names = SchoolNames(Input(2026, listOf(Lesson("1_ES", cell.subject, cell.teacher, cell.room)), legend,
            syllabus = syllabus(subject("芸術（音楽）", "見本　三郎", grade = 1), subject("芸術（美術）", "模擬　一郎", grade = 1),
                subject("芸術（書道）", "試験　花子", grade = 1), department = "51")))
        fun shown(art: ArtElective?) = names.rules.lessonNames(lesson, LessonVisibility(art, listOf("1_ES"), names.rules))
            .let { listOf(it.detailSubject, it.detailTeacher, it.detailRoom) }
        assertEquals(listOf("芸術（美術・書道・音楽）", "模擬　一郎・試験　花子・見本　三郎", "架空美術室・架空書道室・架空音楽室"), shown(null))
        assertEquals(listOf("芸術（美術）", "模擬　一郎", "架空美術室"), shown(ArtElective.art))
        assertEquals(listOf("芸術（音楽）", "見本　三郎", "架空音楽室"), shown(ArtElective.music))
    }

    @Test fun returnUsesItsOwnNotesAndOtherNotesFillOnlyMissingRooms() {
        val lesson = Lesson("2_CN", "架空化学", room = "架A")
        val returned = lesson.copy(room = "返B")
        val exam = lesson.copy(room = "試C")
        val names = SchoolNames(Input(2026, listOf(lesson), RoomLegend(listOf(Room("架A", "架空教室A"))),
            exam = listOf(lesson, exam), examLegend = RoomLegend(listOf(Room("試C", "架空試験室"))),
            returned = listOf(lesson, returned, exam), returnLegend = RoomLegend(listOf(Room("架A", "架空別室", "別棟2階"),
                Room("返B", "架空返却室")))))
        assertEquals("架空教室A", names.shown(lesson)[2])
        assertEquals("架空教室A", names.shown(lesson, SpecialScheduleKind.exam)[2])
        assertEquals("架空別室（別棟2階）", names.shown(lesson, SpecialScheduleKind.examReturn)[2])
        assertEquals("架空返却室", names.shown(returned, SpecialScheduleKind.examReturn)[2])
        assertEquals("架空試験室", names.shown(exam, SpecialScheduleKind.examReturn)[2])
    }

    @Test fun anAmbiguousWeeklyRoomStaysUndecidedEvenWhenOnlyTheReturnLessonUsesIt() {
        val lesson = Lesson("2_CN", "架空化学", room = "架A")
        val names = SchoolNames(Input(2026, returned = listOf(lesson),
            weeklyLegend = RoomLegend(listOf(Room("架A", "架空教室", "甲棟"), Room("架A", "架空教室", "乙棟"))),
            returnLegend = RoomLegend(listOf(Room("架A", "架空別室")))))
        assertEquals("架A", names.shown(lesson)[2])
        assertEquals("架空別室", names.shown(lesson, SpecialScheduleKind.examReturn)[2])
    }

    @Test fun changeOnlyPrefixesRequireASubjectAndLeaveEventsAlone() {
        val fields = listOf("架空化学（模擬）（架A）", "架電工（試）", "架空行事", "電工")
        val names = SchoolNames(Input(2026, listOf(Lesson("2_CN", "架空化学", "模擬", "架A")),
            RoomLegend(listOf(Room("架A", "架空教室A"))), changes = fields.map { ChangeField("2_CN", it) },
            syllabus = syllabus(subject("架空化学", "模擬　一郎"), subject("架空電子工学", "試験　花子"))))
        fun separated(index: Int): List<String> {
            val found = names.rules.separatingChangeField(fields[index], "2_CN", 2026)
            return names.shown(Lesson("2_CN", found.subject, found.teacher, found.room))
        }
        assertEquals(listOf("架空化学", "模擬　一郎", "架空教室A"), separated(0))
        assertEquals(listOf("架空電子工学", "試験　花子", ""), separated(1))
        assertEquals(listOf("架空行事", "", ""), separated(2))
        assertEquals(listOf("電工", "", ""), separated(3))
    }

    @Test fun displayAndVisibilityRevisionsIgnoreInputOrder() {
        val rows = listOf(Lesson("2_CN", "架空化学", "模擬"), Lesson("2_CN", "留 架空日本語", "試験"))
        fun names(lessons: List<Lesson>, teacher: String) = SchoolNames(Input(2026, lessons,
            syllabus = syllabus(subject("架空化学", teacher), subject("架空日本語", "試験　花子"))))
        val first = names(rows, "模擬　一郎")
        assertEquals(first, names(rows.reversed(), "模擬　一郎"))
        assertTrue(first.rules.isInternationalStudentSubject("架空日本語", "2_CN"))
        assertFalse(first.rules.isInternationalStudentSubject("架空化学", "2_CN"))
        val second = names(rows, "模擬　二郎")
        assertNotEquals(first.revision, second.revision)
        assertEquals(first.visibilityRevision, second.visibilityRevision)
        assertNotEquals(first.visibilityRevision, names(rows.take(1), "模擬　一郎").visibilityRevision)
    }

    @Test fun nicknamesVariantsAndInitialsOnlyExpandWithinTheSubject() {
        val row = Lesson("2_CN", "ＡＩ・工学２", "高崎／ハナ, 未知")
        val source = syllabus(subject("AI工学Ⅱ", "髙﨑　見本", "試験　花子（ハナ）"), subject("AI工学", "架空　甲"))
        val names = SchoolNames(Input(2026, listOf(row), syllabus = source))
        assertEquals(listOf("AI工学Ⅱ", "髙﨑　見本／試験　花子（ハナ）, 未知", ""), names.shown(row))
        assertEquals("AI工学2", SchoolNameMatching.key("ＡＩ・工学Ⅱ"))
    }

    @Test fun roomPrefixesMustBeUniqueAndCannotEndInANumber() {
        val rows = listOf("架空", "架空北", "第2", "架空西").map { Lesson("2_CN", "架空科目", room = it) }
        val legend = RoomLegend(listOf(Room(null, "架空北室"), Room(null, "架空南室"), Room(null, "第2実験室")))
        val names = SchoolNames(Input(2026, rows, legend))
        assertEquals(listOf("架空", "架空北室", "第2", "架空西"), rows.map { names.shown(it)[2] })
    }

    @Test fun departmentsFollowEntranceYear() {
        fun ids(name: String, year: Int) = SchoolNameMatching.departmentIDs(name, year)
        assertEquals(setOf("49", "50", "51"), ids("1_CN", 2026))
        assertEquals(setOf("36"), ids("2_ES", 2026))
        assertEquals(setOf("51"), ids("2_IT", 2027))
        assertEquals(setOf("38"), ids("AI_1", 2026))
        assertEquals(setOf("27"), ids("AI_2", 2024))
        assertEquals(setOf("17"), ids("5_CN", 2022))
        assertTrue(ids("4_XY", 2026).isEmpty())
        assertTrue(ids("架空", 2026).isEmpty())
    }
}
