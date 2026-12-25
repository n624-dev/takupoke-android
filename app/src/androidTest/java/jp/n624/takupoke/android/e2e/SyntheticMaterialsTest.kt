package jp.n624.takupoke.android.e2e

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import jp.n624.takupoke.android.pdf.PDFKitReader
import jp.n624.takupoke.android.testing.SampleData
import jp.n624.takupoke.core.changes.ChangeNormalizer
import jp.n624.takupoke.core.changes.XLSXReader
import jp.n624.takupoke.core.common.iso8601
import jp.n624.takupoke.core.common.schoolYear
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.pdf.PDFSchoolParser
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
}
