package jp.n624.takupoke.android.pdf

import androidx.test.platform.app.InstrumentationRegistry
import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSFloat
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.common.PDStream
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import jp.n624.takupoke.core.timetable.TimetableDaySchedule
import jp.n624.takupoke.android.testing.SyntheticPage
import jp.n624.takupoke.android.testing.syntheticPdf
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.pdf.PDFArrow
import jp.n624.takupoke.core.pdf.PDFLesson
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.pdf.PDFSchoolParser
import jp.n624.takupoke.core.pdf.PDFTimetableSlot
import jp.n624.takupoke.core.recovery.RecoveryConversion
import jp.n624.takupoke.core.recovery.RecoveryDocumentKind
import jp.n624.takupoke.core.recovery.RecoveryEngine
import jp.n624.takupoke.core.recovery.RecoveryPolicy
import jp.n624.takupoke.core.recovery.RecoveryPreview
import jp.n624.takupoke.core.recovery.RecoverySelectedSource
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.special.SpecialScheduleLesson
import jp.n624.takupoke.core.special.SpecialScheduleParser
import jp.n624.takupoke.core.special.TimetableLessonNames
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** PDFBox writes the pages, compressed streams, page tree and cross-reference table.
 * Only the embedded box font is taken from the small font fixture. */
private class Sheet(val width: Int, val height: Int) {
    private val commands = StringBuilder()
    val alphabet = mutableSetOf<Char>()

    fun draw(command: String) {
        commands.appendLine(command)
    }

    fun line(x: Int, y: Int, endX: Int, endY: Int) = draw("$x ${height - y} m $endX ${height - endY} l S")

    fun text(value: String, x: Int, baseline: Int, size: Int = 6) {
        alphabet.addAll(value.toList())
        draw("BT /F1 $size Tf $x ${height - baseline} Td <$value> Tj ET")
    }

    fun content(codes: Map<Char, String>) = Regex("(?<!<)<([^<>]*)>").replace(commands) { match ->
        match.groupValues[1].map(codes::getValue).joinToString("", "<", ">")
    }.toByteArray(Charsets.US_ASCII)
}

private fun printSheets(sheets: List<Sheet>, read: (File, String) -> Unit) {
    val alphabet = sheets.flatMap { it.alphabet }.distinct().sorted()
    val codes = alphabet.withIndex().associate { (i, c) -> c to (i + 1).toString(16).padStart(4, '0') }
    val font = SyntheticPage(2000.0, 100.0).apply { write(alphabet.joinToString(""), 10.0, 10.0) }
    val file = File.createTempFile("printed-", ".pdf", InstrumentationRegistry.getInstrumentation().targetContext.cacheDir)
    try {
        PDDocument.load(syntheticPdf(font)).use { pdf ->
            val resources = pdf.getPage(0).resources
            val colours = COSDictionary()
            for (name in listOf("CalGray", "CalRGB")) {
                val white = COSArray()
                for (component in listOf(0.9505f, 1f, 1.089f)) white.add(COSFloat(component))
                val parameters = COSDictionary()
                parameters.setItem(COSName.getPDFName("WhitePoint"), white)
                val space = COSArray()
                space.add(COSName.getPDFName(name))
                space.add(parameters)
                colours.setItem(COSName.getPDFName(name), space)
            }
            resources.cosObject.setItem(COSName.getPDFName("ColorSpace"), colours)
            pdf.removePage(0)
            for (sheet in sheets) {
                val page = PDPage(PDRectangle(sheet.width.toFloat(), sheet.height.toFloat()))
                page.resources = resources
                val stream = PDStream(pdf)
                stream.createOutputStream(COSName.FLATE_DECODE).use { it.write(sheet.content(codes)) }
                page.setContents(stream)
                pdf.addPage(page)
            }
            pdf.save(file)
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
        read(file, digest)
    } finally {
        file.delete()
    }
}

class PrintedTimetableTest {
    private val classes = listOf("1_1", "1_2", "1_3") +
        (2..5).flatMap { listOf("${it}_CN", "${it}_ES", "${it}_IT") } + listOf("AI_1", "AI_2")
    private val fields = listOf("架空科目甲", "架空教員乙", "仮想教室丙")
    private val days = listOf(4, 1, 5, 2, 3)
    private enum class Damage { Day, Class, Teacher, Parallel }

    private fun tuple(id: Int): List<String> {
        val mark = listOf("lI1", "O0", "B2O3", "B203", "I1l", "0O")[id % 6]
        val space = if (id % 7 == 0) " " else ""
        val prefix = if (id % 3 == 0) "仮想" else "架空"
        return listOf("${prefix}甲$space$mark$id", "${prefix}乙$id$space$mark", "仮室丙$mark$space$id")
    }

    private fun ordered(day: Int, variant: Int, damage: Damage?): Sheet {
        val width = if (variant == 0) 118 else 129
        val height = if (variant == 0) 76 else 82
        val left = if (variant == 0) 118 else 140
        val right = left + width * 8
        val bottom = 90 + height * 17
        return Sheet(right + 26, bottom + 34).apply {
            draw("0.6 w")
            text("2027年度 前期", 24, 24, 10)
            line(left, 36, right, 36)
            if (day != 3 || damage != Damage.Day) text("月火水木金"[day - 1].toString(), left + 4 * width - 4, 53, 11)
            line(24, 62, right, 62)
            line(24, 62, 24, bottom)
            for (n in 0..17) line(24, 90 + n * height, right, 90 + n * height)
            for (n in 0..8) {
                val x = left + n * width
                line(x, if (n == 0 || n == 8) 36 else 62, x, bottom)
                if (n < 8) text((n + 1).toString(), x + width / 2, 80, 10)
            }
            for (row in 0..16) {
                val index = (row * 7 + 16 - variant) % 17
                val top = 90 + row * height
                if (index != 16 || damage != Damage.Class) text(classes[index], 32, top + height / 2 + 4, 10)
                for (column in 0..7) {
                    val values = tuple(variant * 1000 + (day - 1) * 136 + index * 8 + column + 1)
                    for ((role, value) in values.withIndex()) {
                        val first = row == 0 && column == 0
                        if (first && day == 2 && role == 1 && damage == Damage.Teacher) continue
                        val plural = first && day == 1 && role == 0 && damage == Damage.Parallel
                        text(if (plural) "架空甲・架空丁" else value, left + column * width + 6, top + 16 + role * (height - 22) / 3, 8)
                    }
                }
            }
        }
    }

    private fun readDays(variant: Int = 0, damage: Damage? = null) {
        val order = if (variant == 0) days else days.reversed()
        printSheets(order.map { ordered(it, variant, damage) }) { file, hash ->
            val strict = PDFKitReader.read(file, MaterialKind.timetable) {}
            assertEquals(5, strict.size)
            val refusal = assertThrows(PDFParseError::class.java) {
                PDFSchoolParser.parse(strict, MaterialKind.timetable, hash, file.name)
            }
            assertTrue(RecoveryPolicy.eligible(refusal))
            val pages = PDFKitReader.readForRecovery(file, true) {}
            val kind = RecoveryDocumentKind.timetable
            if (damage != null) {
                val failure = assertThrows(PDFParseError::class.java) { RecoveryEngine.recover(pages, kind, hash) }
                assertEquals(PDFParseError.Code.ambiguous, failure.code)
                return@printSheets
            }
            val (document, result) = RecoveryEngine.recover(pages, kind, hash)
            assertEquals(680, document.cells.size)
            assertEquals(680, document.requiredSlots.distinct().size)
            assertTrue(document.cells.all { it.orderedRowProof?.sourceIds?.size == 3 })
            val period = SchoolDataPeriod(LocalDate.of(2027, 4, 1))
            val source = RecoverySelectedSource(kind, file, hash, file.name, file.name, period)
            val analysis = RecoveryConversion.timetable(RecoveryPreview(document, result, source))
            assertEquals(2027, analysis.schoolYear)
            assertEquals("前期", analysis.term)
            assertEquals(680, analysis.lessons.size)
            val actual = analysis.lessons.groupBy { Triple(it.className, it.weekday, it.period) }
            for (day in 1..5) for ((index, name) in classes.withIndex()) for (p in 1..8) {
                val values = tuple(1000 * variant + ((day - 1) * classes.size + index) * 8 + p)
                val names = TimetableLessonNames(values[0], values[1], values[2])
                val expected = PDFLesson(name, day, p, names, values.joinToString("\n"), order.indexOf(day) + 1)
                assertEquals(listOf(expected), actual[Triple(name, day, p)])
            }
        }
    }

    @Test fun readsEveryOrderedField() = readDays()
    @Test fun keepsSpacesAndLookalikesAfterReorderingAndResizing() = readDays(1)
    @Test fun missingDay() = readDays(damage = Damage.Day)
    @Test fun missingClass() = readDays(damage = Damage.Class)
    @Test fun missingTeacher() = readDays(damage = Damage.Teacher)
    @Test fun unpairedSubjects() = readDays(damage = Damage.Parallel)

    private fun Sheet.grid(rows: List<String>, first: Int, step: Int, merged: Boolean = false) {
        val bottom = first + rows.size * step
        for (n in 0..rows.size) line(10, first + n * step, 4100, first + n * step)
        for (x in listOf(10, 50)) line(x, first, x, bottom)
        for (n in 0..40) {
            val x = 100 + n * 100
            line(x, first - 20, x, if (merged && n == 1) first else bottom)
            if (n < 40) text((n % 8 + 1).toString(), x + 46, first - 7)
        }
        for ((index, name) in rows.withIndex()) {
            val y = first + index * step + step / 2
            text(name.substringBefore('_'), 20, y)
            text(name.substringAfter('_'), 60, y)
        }
    }

    private fun Sheet.lesson(x: Int, top: Int, values: List<String> = fields) {
        values.forEachIndexed { i, value -> if (value.isNotEmpty()) text(value, x, top + 10 + i * 12) }
    }

    private fun wide(damaged: Boolean = false) = Sheet(4150, 1100).apply {
        text("令和14年度後期時間割", 100, 20)
        for ((day, label) in "月火水木金".withIndex()) text(label.toString(), 490 + 800 * day, 65)
        line(100, 80, 4100, 80)
        grid(classes, 100, 54, merged = true)
        for (row in classes.indices) {
            lesson(108, 100 + row * 54, listOf("架空甲$row", "架空乙$row", "仮室$row"))
            lesson(308, 100 + row * 54, listOf("甲・乙", "師・長", if (damaged && row == 16) "室" else "・室"))
            lesson(4008, 100 + row * 54, listOf("架空末$row"))
        }
        text("架空注記", 120, 1060)
    }

    @Test
    fun wideTableKeepsMergedParallelAndEmptySlots() = printSheets(listOf(wide())) { file, hash ->
        val pages = PDFKitReader.read(file, MaterialKind.timetable) {}
        val read = PDFSchoolParser.parse(pages, MaterialKind.timetable, hash, file.name)
        assertEquals(2032, read.schoolYear)
        assertEquals("後期", read.term)
        assertEquals(680, read.strictTimetableSlots?.distinct()?.size)
        val expected = classes.flatMapIndexed { row, name ->
            val pair = "甲・乙\n師・長\n・室"
            listOf(1, 2).map { p ->
                PDFLesson(name, 1, p, TimetableLessonNames("架空甲$row", "架空乙$row", "仮室$row"), "架空甲$row\n架空乙$row\n仮室$row", 1)
            } + listOf(
                PDFLesson(name, 1, 3, TimetableLessonNames("甲", "師"), pair, 1),
                PDFLesson(name, 1, 3, TimetableLessonNames("乙", "長", "室"), pair, 1),
                PDFLesson(name, 5, 8, TimetableLessonNames("架空末$row"), "架空末$row", 1),
            )
        }
        assertEquals(expected.groupingBy { it }.eachCount(), read.lessons.groupingBy { it }.eachCount())
    }

    @Test
    fun mismatchedParallelEvidenceInLastRowRejectsTheEntireWeek() = printSheets(listOf(wide(true))) { file, hash ->
        val pages = PDFKitReader.read(file, MaterialKind.timetable) {}
        val failure = assertThrows(PDFParseError::class.java) { PDFSchoolParser.parse(pages, MaterialKind.timetable, hash, file.name) }
        assertEquals(PDFParseError.Stage.parallelLessons, failure.stage)
    }

    private data class Cell(val row: Int, val column: Int, val width: Int, val names: List<TimetableLessonNames>)

    private fun denseCells(): List<Cell> = buildList {
        for (group in 0 until 85) {
            var period = 0
            while (period < 8) {
                val length = when {
                    period == 0 && group < 60 -> 3
                    period == 0 || period == 3 && group < 26 -> 2
                    else -> 1
                }
                val id = size + 1
                val names = when {
                    id % 6 == 0 && id <= 456 -> emptyList()
                    id % 12 == 1 && id <= 385 -> listOf(
                        TimetableLessonNames("甲$id", "師$id"), TimetableLessonNames("乙$id", "長$id", "室$id"),
                    )
                    else -> listOf(TimetableLessonNames("架空科$id", "架空師$id", if (id % 7 == 0) "" else "架空室$id"))
                }
                add(Cell(group / 5, (group % 5) * 8 + period, length, names))
                period += length
            }
        }
    }

    private fun dense(labelled: Boolean, coloured: Boolean, rows: Int = 17, obscure: Boolean = false) {
        val cells = denseCells().filter { it.row < rows }
        val sheet = Sheet(1450, 990).apply {
            text("令和14年度後期時間割", 90, 25)
            line(90, 40, 1370, 40)
            for ((day, label) in "月火水木金".withIndex()) {
                line(90 + day * 256, 40, 90 + day * 256, 60)
                text(label.toString(), 215 + day * 256, 54)
            }
            line(1370, 40, 1370, 60)
            line(90, 60, 1370, 60)
            for (n in 0..40) {
                val x = 90 + n * 32
                line(x, 60, x, 80)
                if (n < 40) text((n % 8 + 1).toString(), x + 13, 73)
            }
            for (n in 0..rows) line(10, 80 + n * 47, 1370, 80 + n * 47)
            for (x in listOf(10, 50, 1370)) line(x, 80, x, 80 + rows * 47)
            for ((row, name) in classes.take(rows).withIndex()) {
                text(name.substringBefore('_'), 20, 105 + row * 47)
                text(name.substringAfter('_'), 60, 105 + row * 47)
            }
            var ink = 0
            for (cell in cells) {
                val x = 90 + cell.column * 32
                val y = 80 + cell.row * 47
                line(x, y, x, y + 47)
                if (cell.names.isEmpty()) continue
                if (obscure && cell.row == 0 && cell.column == 3) {
                    draw("q 0 g ${x + 3} ${height - y - 34} 24 28 re f Q")
                    continue
                }
                val lines = listOf(
                    cell.names.joinToString("・") { it.subject },
                    cell.names.joinToString("・") { it.teacher },
                    cell.names.joinToString("・") { it.room },
                )
                for ((role, value) in lines.withIndex()) {
                    val prefix = if (labelled && cell.names.size == 1) listOf("科目:", "教員:", "教室:")[role] else ""
                    val printed = prefix + value
                    if (printed.isEmpty()) continue
                    draw("BT /F1 2 Tf ${x + 3} ${height - y - 10 - role * 13} Td")
                    for (letter in printed) {
                        alphabet += letter
                        val tint = ink++ % 550 == 0 && ink <= 6500
                        if (tint && coloured) draw("0.02 0.04 0.12 rg")
                        draw("<$letter> Tj")
                        if (tint && coloured) draw("0 g")
                    }
                    draw("ET")
                }
            }
            text("架空注記", 90, 940)
        }
        printSheets(listOf(sheet)) { file, hash ->
            val period = SchoolDataPeriod(LocalDate.of(2032, 10, 4))
            val kind = RecoveryDocumentKind.timetable
            fun recovered() = RecoveryEngine.recover(PDFKitReader.readForRecovery(file, true) {}, kind, hash)
            if (obscure) {
                assertThrows(PDFParseError::class.java) { recovered() }
                return@printSheets
            }
            val (doc, result) = recovered()
            if (rows == 17) {
                assertEquals(509, doc.cells.size)
                assertEquals(111, doc.cells.count { it.slots.size > 1 })
                assertEquals(76, doc.cells.count { it.confirmedEmpty })
                assertEquals(33, doc.cells.count { it.parallelCount == 2 })
            }
            val source = RecoverySelectedSource(kind, file, hash, file.name, file.name, period)
            val analysis = RecoveryConversion.timetable(RecoveryPreview(doc, result, source))
            assertEquals(2032, analysis.schoolYear)
            assertEquals("後期", analysis.term)
            val expected = cells.flatMap { cell ->
                (0 until cell.width).map { offset ->
                    val key = PDFTimetableSlot(classes[cell.row], cell.column / 8 + 1, cell.column % 8 + offset + 1)
                    key to cell.names
                }
            }.toMap()
            assertEquals(rows * 40, expected.size)
            assertEquals(expected.keys, doc.requiredSlots.map { PDFTimetableSlot(it.className, it.day.toInt(), it.period) }.toSet())
            assertEquals(expected.filterValues { it.isNotEmpty() }, analysis.lessons.groupBy(
                { PDFTimetableSlot(it.className, it.weekday, it.period) }, { it.names },
            ))
            if (!labelled) {
                val pages = PDFKitReader.read(file, MaterialKind.timetable) {}
                val strict = PDFSchoolParser.parse(pages, MaterialKind.timetable, hash, file.name)
                assertEquals(expected.keys, strict.strictTimetableSlots?.toSet())
                assertEquals(expected.filterValues { it.isNotEmpty() }, strict.lessons.groupBy(
                    { PDFTimetableSlot(it.className, it.weekday, it.period) }, { it.names },
                ))
            }
        }
    }

    @Test fun denseUnlabelledTable() = dense(false, false)
    @Test fun denseColouredTable() = dense(false, true)
    @Test fun denseLabelledControl() = dense(true, false)
    @Test fun denseColouredLabelledControl() = dense(true, true)
    @Test fun sixteenClassesHaveExactly640Periods() = dense(false, false, rows = 16)
    @Test fun unreadableInkIsNotAnEmptyLesson() = dense(false, false, obscure = true)

    private fun Sheet.style(mode: Int, layer: String, body: Sheet.() -> Unit) {
        val decoration = "q 0.7 g 12 10 50 1 re f Q"
        if (layer == "before") draw(decoration)
        if (layer == "background") draw("q 0.9 g 0 0 $width $height re f Q")
        draw("0.25 w BT $mode Tr ET")
        body()
        if (layer == "after") draw(decoration)
    }

    private fun modes(verify: (Int, String) -> Unit) {
        for (mode in 0..2) for (layer in listOf("plain", "before", "after", "background")) verify(mode, layer)
    }

    @Test
    fun normalTextModesAndPaintOrder() = modes { mode, layer ->
        val rows = listOf("1_1", "2_CN", "AI_1")
        val sheet = Sheet(4150, 600).apply {
            style(mode, layer) {
                text("令和14年度前期時間割", 100, 20)
                line(100, 80, 4100, 80)
                grid(rows, 100, 54)
                for (row in rows.indices) lesson(108 + row * 900, 100 + row * 54)
            }
        }
        printSheets(listOf(sheet)) { file, hash ->
            val pages = PDFKitReader.read(file, MaterialKind.timetable) {}
            val read = PDFSchoolParser.parse(pages, MaterialKind.timetable, hash, file.name)
            assertEquals(2032, read.schoolYear)
            assertEquals("前期", read.term)
            assertEquals(rows.mapIndexed { row, name ->
                PDFLesson(name, row + 1, row + 1, TimetableLessonNames(fields[0], fields[1], fields[2]), fields.joinToString("\n"), 1)
            }, read.lessons.sortedBy { it.weekday })
        }
    }

    private val dates = (1..5).map { "2032-04-0$it" }
    private fun chart(count: Int) = (1..count).associateWith {
        val hour = (7 + it).toString().padStart(2, '0')
        "$hour:00〜$hour:40"
    }

    private fun Sheet.clocks(count: Int, start: Int) {
        for ((p, range) in chart(count)) text("${p}時限目${range.replace('〜', '~')}", 20, start + 15 * p)
    }

    private fun checkSpecial(sheets: List<Sheet>, kind: SpecialScheduleKind, expected: List<SpecialScheduleLesson>) {
        printSheets(sheets) { file, hash ->
            val read = SpecialScheduleParser.parse(PDFKitReader.readSpecial(file) {}, kind, hash, file.name)
            assertEquals(2032, read.schoolYear)
            assertEquals(classes.sorted(), read.coveredClasses)
            assertEquals(dates, read.coveredDates)
            assertEquals(chart(kind.periodCount), read.periodTimes)
            assertEquals(expected.sortedBy { it.className }, read.lessons.sortedBy { it.className })
        }
    }

    @Test
    fun sixExamPagesKeepTheirClassDatePeriodAndSourcePage() = modes { mode, layer ->
        checkSpecial(examSheets(mode, layer), SpecialScheduleKind.exam, classes.mapIndexed { index, name ->
            val p = index % 3 + 1
            SpecialScheduleLesson(dates[p - 1], name, p, p, p, chart(6).getValue(p), fields, index / 3 + 1)
        })
    }

    private fun examSheets(mode: Int, layer: String, printed: Boolean? = null): List<Sheet> {
        return classes.chunked(3).map { group ->
            Sheet(1100, 600).apply {
                style(mode, layer) {
                    text("令和14年度試験時間割", 20, 20)
                    val count = group.size * 6
                    for ((index, name) in group.withIndex()) {
                        val label = if (name.startsWith("AI_")) "${name.last()}年" else name.replace('_', '-')
                        text(label, 235 + index * 300, 72)
                        if (printed != null && name == "1_1") {
                            lesson(155, 110)
                            lesson(205, 110)
                        } else lesson(105 + index * 350, 110 + index * 42)
                    }
                    for (n in 0..count) {
                        val x = 100 + n * 50
                        line(x, 110, x, 320)
                        if (n < count) text((n % 6 + 1).toString(), x + 22, 101)
                    }
                    line(10, 110, 10, 320)
                    for (n in 0..5) {
                        val y = 110 + n * 42
                        line(10, y, 100 + count * 50, y)
                        if (n < 5) text("4月${n + 1}日", 20, y + 20)
                    }
                    if (printed == null) clocks(6, 440) else {
                        val times = listOf("8:10~8:55", "9:20~10:00", "10:15~10:55", "11:50~12:35", "13:20~14:05", "14:20~15:05")
                        times.forEachIndexed { i, value -> text("${i + 1}時限目$value", 20, 455 + i * 15) }
                        if (printed) text("2・3時限連続9:20~10:40", 300, 455)
                    }
                }
            }
        }
    }

    @Test
    fun adjacentExamCellsUseOnlyAnExplicitContinuousClock() {
        for (printed in listOf(true, false)) printSheets(examSheets(0, "plain", printed)) { file, hash ->
            val read = SpecialScheduleParser.parse(PDFKitReader.readSpecial(file) {}, SpecialScheduleKind.exam, hash, file.name)
            assertEquals(18, read.lessons.size)
            val first = read.lessons.filter { it.className == "1_1" }
            assertEquals(listOf(2, 3), first.map { it.period })
            assertEquals(listOf(2, 3), first.map { it.spanStart })
            assertEquals(listOf(2, 3), first.map { it.spanEnd })
            assertEquals(listOf("09:20〜10:00", "10:15〜10:55"), first.map { it.timeRange })
            assertEquals(if (printed) "09:20〜10:40" else null, read.consecutiveTimes?.get("2-3"))
            val schedule = TimetableDaySchedule(null, null, null, listOf(read), true)
            val day = LocalDate.of(2032, 4, 1)
            val card = schedule.blocks(day, "1_1", false).single()
            assertEquals(2 to 3, card.startPeriod to card.endPeriod)
            if (printed) assertEquals("09:20〜10:40", schedule.cardTime(card, day, "1_1"))
            for ((minute, active) in listOf("05" to printed, "45" to !printed)) {
                val time = Instant.parse("2032-04-01T01:${minute}:00Z")
                assertEquals(active, schedule.isInProgress(card, day, "1_1", time))
            }
        }
    }

    @Test
    fun returnChartAppliesOnlyToTheFirstDay() = modes { mode, layer -> readReturn(mode, layer) }

    @Test
    fun headingsAbovePeriodFourAreNeverLessons() {
        for (merged in listOf(true, false)) readReturn(0, "plain", merged)
    }

    private fun readReturn(mode: Int, layer: String, merged: Boolean? = null) {
        val sheet = Sheet(2200, 1400).apply {
            style(mode, layer) {
                text("令和14年度試験返却時間割", 20, 20)
                for (day in 0..4) text("4/${day + 1}", 150 + day * 400, 72)
                line(110, 110, 110, 834)
                for (n in 0..40) {
                    val x = 140 + n * 50
                    line(x, 110, x, 834)
                    if (n < 40) text((n % 8 + 1).toString(), x + 14, 101)
                }
                for (n in 0..17) {
                    val y = 120 + n * 42
                    if (n == 0 && merged != null) {
                        line(if (merged) 0 else 110, 110, 2140, 110)
                        if (merged) {
                            line(140, y, 2140, y)
                            text("2コマ", 595, 118, 4)
                        } else {
                            line(0, y, 240, y)
                            line(340, y, 2140, y)
                        }
                        text("3ｺﾏ", 245, 118, 4)
                        text("4ｺﾏ", 295, 118, 4)
                        lesson(295, 120)
                    } else line(0, y, 2140, y)
                    if (n == 17) break
                    if (n % 3 == 1) text(classes[n].substringBefore('_'), 30, y + 23)
                    text(classes[n].substringAfter('_'), 120, y + 23)
                }
                lesson(145, 120)
                lesson(595, 288)
                lesson(2095, 792)
                text("4月1日の時間割は以下のとおりです。", 1300, 950)
                text("4月2日~5日は通常の授業日どおりの授業時間です。", 1300, 970)
                clocks(8, 1100)
            }
        }
        val additional = if (merged == null) emptyList() else listOf(
            SpecialScheduleLesson(dates[0], "1_1", 4, 4, 4, "11:00〜11:40", fields, 1),
        )
        checkSpecial(listOf(sheet), SpecialScheduleKind.examReturn, listOf(
            SpecialScheduleLesson(dates[0], "1_1", 1, 1, 1, "08:00〜08:40", fields, 1),
            SpecialScheduleLesson(dates[1], "2_ES", 2, 2, 2, "09:35〜10:20", fields, 1),
            SpecialScheduleLesson(dates[4], "AI_2", 8, 8, 8, "15:15〜16:00", fields, 1),
        ) + additional)
    }
}

class PrintedVisibilityTest {
    private fun sample(before: String = "", after: String = "") = Sheet(220, 180).apply {
        line(10, 120, 200, 120)
        draw(before)
        text("甲 乙", 40, 80, 10)
        draw(after)
    }

    @Test
    fun visibleDeviceInkAndRestoredPaintKeepEveryPrintedPosition() {
        val colours = listOf(
            "/CalGray cs 0.2 sc", "/CalRGB cs 0.2 0.4 0.6 scn", "/DeviceRGB cs 0.2 0.3 0.8 sc",
            "0 g", "0.5 g", "0.2 0.3 0.8 rg", "0.5 0 0 0 k", "q 1 g Q", "1 G",
            "q 1 1 1 rg 1 G Q", "0.9 g 10 80 150 50 re f 0 g", "0.25 w 1 g 0 G BT 2 Tr ET",
        )
        printSheets(colours.map { sample(it) }) { file, _ ->
            val strict = PDFKitReader.read(file, MaterialKind.timetable) {}
            val recovery = PDFKitReader.readForRecovery(file, true) {}
            assertEquals(colours.size, recovery.size)
            assertEquals(colours.size, strict.size)
            for ((plain, complete) in strict.zip(recovery)) {
                assertEquals(listOf("甲", "乙"), plain.glyphs.map { it.text })
                assertEquals(listOf("甲", " ", "乙"), complete.glyphs.map { it.text })
                assertEquals(listOf(40.0, 50.0, 60.0), complete.glyphs.map { it.x })
                assertEquals(plain.glyphs, complete.glyphs.filterNot { it.text == " " })
                assertEquals(1, complete.lines.size)
                assertEquals(plain.lines, complete.lines)
            }
        }
    }

    private fun refuses(sheet: Sheet) = printSheets(listOf(sheet)) { file, _ ->
        val error = assertThrows(PDFParseError::class.java) { PDFKitReader.readForRecovery(file, true) {} }
        assertEquals(PDFParseError.Code.unsupported, error.code)
        assertEquals(PDFParseError.Stage.paintVisibility, error.stage)
    }

    @Test
    fun invisibleTextAndOpaqueRepaintingCannotCertifyASelectablePage() {
        for (ink in listOf("/CalGray cs 1 sc", "/CalRGB cs 1 1 1 scn", "1 g", "1 1 1 rg", "0 0 0 0 k", "0.999 g", "1 G BT 1 Tr ET", "1.01 g", "-0.1 g")) {
            refuses(sample(ink))
        }
        refuses(sample("0.5 g 10 80 150 50 re f"))
        refuses(sample(after = "1 g 10 80 150 50 re f"))
        refuses(sample(after = "1 g 10 40 195 40 re f"))
        refuses(sample(after = "0.2 w 10 105 m 170 105 l S"))
    }

    @Test
    fun compoundFillsNeedDisjointRectanglesInEitherWindingRule() {
        for (paint in listOf("f", "f*")) {
            val rule = "10 15 60 1 re"
            printSheets(listOf(sample("$rule 70 15 60 1 re $paint"))) { file, _ ->
                val page = PDFKitReader.readForRecovery(file, true) {}.single()
                assertEquals(3, page.lines.size)
                assertEquals(listOf("甲", " ", "乙"), page.glyphs.map { it.text })
            }
            refuses(sample("$rule $rule $paint"))
            refuses(sample("$rule 69 15 60 1 re $paint"))
            refuses(sample("10 15 m 70 16 l 10 16 l 70 15 l h $paint"))
            refuses(sample("10 15 m 70 15 l 10 15 l 10 16 l 70 16 l h $paint"))
        }
    }

    @Test
    fun dashedGhostRulesCannotSupplyVisibleBoundaries() {
        refuses(sample("[0 500] 0 d 10 15 m 200 15 l S"))
    }

    @Test
    fun validTextAndRulesAfterDiscardedCurvesOrRestoredDash() {
        val pages = listOf(sample(), sample("10 15 m 10 40 50 20 70 40 c n"), sample("q [1 2] 0 d Q"))
        printSheets(pages) { file, _ ->
            val read = PDFKitReader.readForRecovery(file, true) {}
            assertEquals(3, read.size)
            // Q starts a new source line even when no glyphs preceded it.
            val plain = read.first()
            assertEquals(listOf(2, 2, 2), plain.glyphs.map { it.sourceLine })
            val restored = plain.copy(glyphs = plain.glyphs.map { it.copy(sourceLine = 3) })
            assertEquals(listOf(plain, plain, restored), read)
        }
    }

    @Test
    fun textArrayOffsetsAndRestoredStateReachBothReaders() {
        val sheet = sample(after = "q 1 g Q BT /F1 10 Tf 90 120 Td [<甲> -200 <乙>] TJ ET")
        printSheets(listOf(sheet)) { file, _ ->
            val normal = PDFKitReader.read(file, MaterialKind.timetable) {}.single()
            val special = PDFKitReader.readSpecial(file) {}.single()
            val complete = PDFKitReader.readForRecovery(file, true) {}.single()
            for (page in listOf(normal, special, complete)) {
                val written = page.glyphs.filterNot { it.text == " " }
                assertEquals(listOf("甲", "乙", "甲", "乙"), written.map { it.text })
                assertEquals(listOf(40.0, 60.0, 90.0, 102.0), written.map { it.x })
                assertEquals(listOf(10.0, 10.0, 10.0, 10.0), written.map { it.width })
                assertEquals(1, page.lines.size)
            }
        }
    }

    @Test
    fun specialAndWeeklyRecoveryRejectHiddenTextAndConcealingClips() {
        for (command in listOf("BT 3 Tr ET", "BT 4 Tr ET", "0 0 10 10 re W n", "/OC BMC", "/Span << /ActualText (Other) >> BDC")) {
            val end = if (command.endsWith("MC") || command.endsWith("DC")) "EMC" else ""
            printSheets(listOf(sample(command, end))) { file, _ ->
                for (weekly in listOf(true, false)) {
                    val failure = assertThrows(PDFParseError::class.java) { PDFKitReader.readForRecovery(file, weekly) {} }
                    assertEquals(PDFParseError.Code.unsupported, failure.code)
                }
            }
        }
        printSheets(listOf(sample("0 g 0 G BT 0 Tr ET"))) { file, _ ->
            val page = PDFKitReader.readForRecovery(file, false) {}.single()
            assertEquals(listOf("甲", " ", "乙"), page.glyphs.map { it.text })
            assertEquals(1, page.lines.size)
        }
    }

    @Test
    fun colourOperatorsCountTowardsPageLimitsAndCanBeCancelled() {
        printSheets(listOf(sample("0 g\n".repeat(1_000_001)))) { file, _ ->
            var checks = 0
            val cancelled = assertThrows(PDFParseError::class.java) {
                PDFKitReader.readForRecovery(file, true) {
                    if (++checks == 17) throw PDFParseError(PDFParseError.Code.cancelled)
                }
            }
            assertEquals(PDFParseError.Code.cancelled, cancelled.code)
            assertEquals(17, checks)
            val limit = assertThrows(PDFParseError::class.java) { PDFKitReader.readForRecovery(file, true) {} }
            assertEquals(PDFParseError.Code.limit, limit.code)
        }
    }

    @Test
    fun inertTagsAndContainedClipsPreserveSpecialText() {
        printSheets(listOf(sample("/Span BMC q 0 0 220 180 re W n /DeviceGray cs 0 sc", "Q EMC"))) { file, _ ->
            val page = PDFKitReader.readForRecovery(file, false) {}.single()
            assertEquals(listOf("甲", " ", "乙"), page.glyphs.map { it.text })
            assertEquals(listOf(40.0, 50.0, 60.0), page.glyphs.map { it.x })
            assertEquals(1, page.lines.size)
        }
    }

    @Test
    fun completeFilledArrowIsKeptByBothStrictReaders() {
        val arrow = "99.7 80 m 100.3 80 l 100.2 31 l 99.8 31 l h 97 32 m 103 32 l 100 26 l h f"
        printSheets(listOf(sample(after = arrow))) { file, _ ->
            for (page in listOf(PDFKitReader.read(file, MaterialKind.timetable) {}.single(), PDFKitReader.readSpecial(file) {}.single())) {
                assertEquals(listOf(PDFArrow(100.0, 100.0, 154.0)), page.arrows)
                assertEquals(2, page.lines.size)
                assertEquals(listOf("甲", "乙"), page.glyphs.map { it.text })
            }
        }
    }
}
