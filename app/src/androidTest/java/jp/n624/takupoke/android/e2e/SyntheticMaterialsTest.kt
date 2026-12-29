package jp.n624.takupoke.android.e2e

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import jp.n624.takupoke.core.common.storageJson
import jp.n624.takupoke.core.mapping.MappingModel
import jp.n624.takupoke.core.mapping.SchoolNames
import jp.n624.takupoke.core.pdf.PDFAnalysis
import jp.n624.takupoke.core.syllabus.SyllabusData
import jp.n624.takupoke.android.pdf.PDFKitReader
import jp.n624.takupoke.android.testing.SampleData
import jp.n624.takupoke.core.changes.ChangeNormalizer
import jp.n624.takupoke.core.changes.XLSXReader
import jp.n624.takupoke.core.common.iso8601
import jp.n624.takupoke.core.common.schoolYear
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.pdf.PDFLesson
import jp.n624.takupoke.core.pdf.PDFSchoolParser
import jp.n624.takupoke.core.special.SpecialScheduleLesson
import jp.n624.takupoke.core.special.TimetableLessonNames
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.special.SpecialScheduleParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The made-up files for device tests pass the real readers and parsers with the expected contents. */
class SyntheticMaterialsTest {
    private fun <T> withFile(bytes: ByteArray, block: (File) -> T): T {
        val file = File.createTempFile("synthetic", null, InstrumentationRegistry.getInstrumentation().targetContext.cacheDir)
        try {
            file.writeBytes(bytes)
            return block(file)
        } finally {
            file.delete()
        }
    }

    private fun special(bytes: ByteArray, kind: SpecialScheduleKind) =
        withFile(bytes) { SpecialScheduleParser.parse(PDFKitReader.readSpecial(it) {}, kind, "digest", "sample.pdf") }

    @Test fun timetable() {
        val result = withFile(SampleData.timetablePdf()) { file ->
            PDFSchoolParser.parse(PDFKitReader.read(file, MaterialKind.timetable) {}, MaterialKind.timetable, "digest", "sample.pdf")
        }
        assertEquals(SampleData.today.schoolYear, result.schoolYear)
        assertEquals(setOf("1_CN", "2_CN", "2_ES"), result.lessons.map { it.className }.toSet())
        val monday = result.lessons.filter { it.className == SampleData.mainClass && it.weekday == 1 }
        assertEquals(listOf(1, 2, 3, 5, 6), monday.map { it.period })
        assertEquals("架空科目A", monday.first().names.subject)
        assertEquals("架空教員A", monday.first().names.teacher)
        assertEquals("架空室201", monday.first().names.room)
        val parallel = result.lessons.filter { it.className == "2_ES" && it.weekday == 1 }
        assertEquals(listOf("架空選択X", "架空選択Y", "架空選択X", "架空選択Y"), parallel.map { it.names.subject })
    }

    @Test fun timetablePdfThroughSavedAnalysisToFullNames() {
        val result = withFile(SampleData.timetablePdf(note = "* 架空室F:架空演習室(架空棟2階)")) {
            PDFSchoolParser.parse(PDFKitReader.read(it, MaterialKind.timetable) {}, MaterialKind.timetable, "digest", "sample.pdf")
        }
        val saved = storageJson.decodeFromString(PDFAnalysis.serializer(), storageJson.encodeToString(PDFAnalysis.serializer(), result))
        val year = saved.schoolYear
        val subject = SyllabusData.Subject("S3", "subject_code", "架空総合演習Ⅲ", "架空", "必修",
            listOf(2), listOf("1Q"), year, listOf("架空教員F　見本"))
        val department = SyllabusData.Department(if (year >= 2027) "49" else "35", year, listOf(subject))
        val syllabus = SyllabusData(2, 1, listOf(department)).validated()
        val key = MappingModel.Key(UUID.randomUUID(), UUID.randomUUID(), "fictional", year)
        val names = SchoolNames(MappingModel.Source(key, saved, null, emptyList(), syllabus).input())
        val lesson = saved.lessons.single { it.className == "2_CN" && it.weekday == 3 && it.period == 3 }
        val shown = names.rules.applying(lesson.names, lesson.className)
        assertEquals("架空演習3", shown.cellSubject)
        assertEquals("架空総合演習Ⅲ", shown.detailSubject)
        assertEquals("架空教員F　見本", shown.detailTeacher)
        assertEquals("架空演習室（架空棟2階）", shown.detailRoom)
        assertEquals(result.lessons, saved.lessons)
    }

    @Test fun exam() {
        val result = special(SampleData.examPdf(), SpecialScheduleKind.exam)
        assertEquals((0L..3L).map { SampleData.examMonday.plusDays(it).iso8601 }, result.coveredDates)
        assertEquals(listOf("2_CN", "2_ES"), result.coveredClasses)
        val first = result.lessons.first { it.className == SampleData.mainClass }
        assertEquals("架空試験11", first.subject)
        assertEquals("架空試験室", first.room)
        assertEquals("08:50〜09:35", first.timeRange)
        assertEquals(16, result.lessons.size)
    }

    @Test fun aDottedDividerSeparatesTwoExamsInOneCell() {
        val upper = listOf("架空点線甲", "架空教員U")
        val lower = listOf("架空点線乙", "架空教員V")
        // The second day of 2-ES, periods 5 and 6: one divider runs across both cells.
        fun lessons(dotted: Boolean) = special(SampleData.examPdf {
            for (x in listOf(494.0, 534.0)) {
                upper.forEachIndexed { index, text -> write(text, x, 220.0 + index * 8, step = 3.0, height = 4.0) }
                lower.forEachIndexed { index, text -> write(text, x, 241.0 + index * 8, step = 3.0, height = 4.0) }
            }
            if (dotted) dotted(237.0, 490.0, 570.0)
        }, SpecialScheduleKind.exam).lessons
        val plain = special(SampleData.examPdf(), SpecialScheduleKind.exam).lessons
        val date = SampleData.examMonday.plusDays(1).iso8601
        val split = listOf(5 to "13:20〜14:05", 6 to "14:20〜15:05").flatMap { (period, time) ->
            listOf(upper, lower).map { SpecialScheduleLesson(date, "2_ES", period, period, period, time, it, 1) }
        }
        val read = lessons(dotted = true)
        assertEquals(split, read.filter { it !in plain })
        assertEquals(plain, read.filter { it in plain })
        assertEquals(2, lessons(dotted = false).count { it !in plain })
    }

    @Test fun examReturn() {
        val result = special(SampleData.returnPdf(), SpecialScheduleKind.examReturn)
        assertEquals(17, result.coveredClasses.size)
        assertEquals((1..5).map { "架空返却$it" }, result.lessons.map { it.subject })
        assertTrue(result.lessons.all { it.className == SampleData.mainClass && it.period == 1 })
    }

    @Test fun changes() {
        val year = SampleData.today.schoolYear
        val rows = withFile(SampleData.changesXlsx()) { XLSXReader.read(it, year) }
        val records = ChangeNormalizer.resolve(rows, year).records
        assertEquals(List(4) { SampleData.mainClass }, records.map { it.className })
        assertTrue(records[2].isCancellation && records[3].isMakeup)
    }

    @Test fun everyTimetablePeriodKeepsItsClassAndOriginalCell() {
        val result = withFile(SampleData.timetablePdf()) { file ->
            PDFSchoolParser.parse(PDFKitReader.read(file, MaterialKind.timetable) {}, MaterialKind.timetable, "digest", "sample.pdf")
        }
        val expected = buildList {
            for (day in 1..5) {
                val letter = 'A' + (day - 1)
                fun lesson(group: String, period: Int, subject: String, teacher: String, room: String, cell: String = "$subject\n$teacher\n$room") {
                    add(PDFLesson(group, day, period, TimetableLessonNames(subject, teacher, room), cell, 1))
                }
                for (period in 1..2) {
                    lesson("1_CN", period, "架空基礎$letter", "架空教員S", "架空室10$day")
                    lesson("2_CN", period, "架空科目$letter", "架空教員$letter", "架空室20$day")
                    if (day == 1) {
                        val cell = "架空選択X・架空選択Y\n架空教員X・架空教員Y\n架空室X・架空室Y"
                        for (name in "XY") lesson("2_ES", period, "架空選択$name", "架空教員$name", "架空室$name", cell)
                    } else {
                        lesson("2_ES", period, "とても長い名前の架空科目と架空総合実験演習", "架空教員甲乙丙丁戊己庚辛壬癸", "架空総合実験棟三階大演習室")
                    }
                }
                lesson("2_CN", 3, "架空演習$day", "架空教員F", "架空室F")
                for (period in 5..6) lesson("2_CN", period, "架空実習$day", "架空教員G", "架空室G")
            }
        }
        val order = compareBy<PDFLesson>({ it.className }, { it.weekday }, { it.period })
        assertEquals(47, result.lessons.size)
        assertEquals(expected.sortedWith(order), result.lessons.sortedWith(order))
    }

    @Test fun examAndReturnKeepEveryClockAndLeaveUnusedPeriodsEmpty() {
        val exam = special(SampleData.examPdf(), SpecialScheduleKind.exam)
        val times = mapOf(
            1 to "08:50〜09:35", 2 to "09:50〜10:35", 3 to "10:50〜11:35",
            4 to "11:50〜12:35", 5 to "13:20〜14:05", 6 to "14:20〜15:05",
        )
        assertEquals(times, exam.periodTimes)
        assertEquals(emptyMap<String, String>(), exam.consecutiveTimes)
        val lessons = buildList {
            for (day in 1..4) for (group in listOf("2_CN", "2_ES")) for (period in listOf(1, 3)) {
                add(SpecialScheduleLesson(
                    SampleData.examMonday.plusDays(day - 1L).iso8601, group, period, period, period, times.getValue(period),
                    listOf("架空試験$day$period", "架空教員T", "架空試験室"), 1,
                ))
            }
        }
        assertEquals(lessons, exam.lessons)
        val returned = special(SampleData.returnPdf(), SpecialScheduleKind.examReturn)
        assertEquals(mapOf(
            1 to "08:50〜09:30", 2 to "09:40〜10:20", 3 to "10:30〜11:10", 4 to "11:20〜12:00",
            5 to "12:50〜13:30", 6 to "13:40〜14:20", 7 to "14:30〜15:10", 8 to "15:20〜16:00",
        ), returned.periodTimes)
        assertEquals(emptyMap<String, String>(), returned.consecutiveTimes)
        val dates = (0L..4L).map { SampleData.returnMonday.plusDays(it).iso8601 }
        assertEquals(dates, returned.coveredDates)
        assertEquals(dates.first(), returned.dedicatedTimeDate)
        assertEquals(dates.mapIndexed { index, date ->
            SpecialScheduleLesson(
                date, "2_CN", 1, 1, 1, if (index == 0) "08:50〜09:30" else "08:50〜09:35",
                listOf("架空返却${index + 1}", "架空教員R", "架空返却室"), 1,
            )
        }, returned.lessons)
    }
}
