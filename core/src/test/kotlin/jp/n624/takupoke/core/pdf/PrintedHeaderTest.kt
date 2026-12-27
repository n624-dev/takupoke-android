package jp.n624.takupoke.core.pdf

import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.special.SpecialDrawing
import jp.n624.takupoke.core.special.TimetableLessonNames
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PrintedHeaderTest {
    private fun SpecialDrawing.label(value: String, x: Double, center: Double) = write(value, x, center - 3, 4.0, 6.0)
    private fun SpecialDrawing.ruleAt(y: Double, left: Double, right: Double = 900.0) = rule(left, y, right, y)
    private fun SpecialDrawing.pair(x: Double, above: Double, below: Double = 140.0) {
        label("架空科目U", x, above)
        label("架空科目V", x, below)
    }

    private fun page(body: SpecialDrawing.() -> Unit): PDFPageLayout = SpecialDrawing(false).apply {
        label("令和14年度前期時間割", 200.0, 20.0)
        for (y in listOf(60.0, 80.0, 160.0, 220.0, 280.0)) ruleAt(y, 10.0, 1100.0)
        for (x in listOf(20.0, 50.0, 100.0)) rule(x, 60.0, x, 280.0)
        for (i in 0..40) {
            val x = 100 + i * 20.0
            rule(x, 60.0, x, 80.0)
            if (i < 40) label((i % 8 + 1).toString(), x + 8, 70.0)
            if (i % 2 == 0) rule(x, 100.0, x, 280.0)
        }
        for ((index, group) in listOf("1" to "ZZ", "2" to "YY", "AI" to "3").withIndex()) {
            label(group.first, 30.0, 130.0 + index * 60)
            label(group.second, 70.0, 130.0 + index * 60)
        }
        label("架空科目Q", 104.0, 112.0)
        label("架空教員Q", 104.0, 130.0)
        label("架空室Q", 104.0, 148.0)
        body()
    }.page(1100.0, 600.0)

    private fun read(page: PDFPageLayout) = PDFSchoolParser.parse(listOf(page), MaterialKind.timetable, "x", "架空.pdf")

    private fun check(page: PDFPageLayout, cells: IntRange, teacherRemoved: Boolean = false, roomSeparated: Boolean = false) {
        val expected = buildList {
            for (i in listOf(0) + cells) for (p in (2 * i + 1)..(2 * i + 2)) {
                val subjects = if (i == 0) (if (roomSeparated) listOf("架空科目Q", "架空室Q") else listOf("架空科目Q")) else listOf("架空科目U", "架空科目V")
                for (subject in subjects) add(Triple((p - 1) / 8 + 1, (p - 1) % 8 + 1, subject))
            }
        }
        val lessons = read(page).lessons
        assertEquals(List(expected.size) { "1_ZZ" }, lessons.map { it.className })
        assertEquals(expected, lessons.map { Triple(it.weekday, it.period, it.names.subject) })
        if (!teacherRemoved) assertEquals(List(2) { "架空教員Q" }, lessons.take(2).map { it.names.teacher })
    }

    @Test
    fun headerGapsAndPartialDivisionsKeepBothLessons() {
        check(page {
            ruleAt(100.0, 100.0, 140.0)
            ruleAt(100.0, 180.0)
            ruleAt(118.0, 140.0, 180.0)
            label("架空時限", 144.0, 90.0)
            pair(144.0, 109.0, 139.0)
        }, 1..1)
        for ((left, right) in listOf(180.0 to 580.0, 180.0 to 740.0, 100.0 to 580.0)) {
            val split = page {
                ruleAt(100.0, 100.0)
                ruleAt(124.0, left, right)
                pair(184.0, 112.0)
            }
            val cleaned = split.glyphs.filterNot { it.x > 100 && it.cy == 130.0 }
            check(split.copy(glyphs = cleaned), 2..2, teacherRemoved = true, roomSeparated = left == 100.0)
        }
    }

    @Test
    fun longDividersDoNotBecomeHeaders() {
        for (band in listOf(false, true)) for (x in 140..300 step 40) for (height in listOf(110.0, 112.0, 124.0)) {
            check(page {
                if (band) ruleAt(100.0, 100.0) else ruleAt(100.0, 10.0, 1100.0)
                ruleAt(height, x.toDouble())
                pair(304.0, height - 6)
            }, 5..5)
        }
    }

    @Test
    fun shortLessonsUnderALowHeadingAreNotPartOfTheHeading() {
        check(page {
            for (x in 100..900 step 40) rule(x.toDouble(), 80.0, x.toDouble(), 100.0)
            ruleAt(90.0, 100.0)
            ruleAt(104.0, 260.0)
            label("架空時限", 144.0, 85.0)
            repeat(16) { pair(264.0 + it * 40, 97.0) }
        }, 4..19)
    }

    @Test
    fun overhangingFragmentsRequireForwardReadingOrder() {
        val original = page { ruleAt(100.0, 10.0, 1100.0) }
        val base = original.glyphs.filterNot { it.x >= 100 && it.cy > 100 }
        val names = listOf("架空科目Q", "架空教員R", "架空部屋S")
        val body = names.flatMapIndexed { row, value ->
            value.mapIndexed { i, c ->
                PDFGlyph(c.toString(), 104 + i * 4.0, 108 + row * 18.0, 5.0, 6.0, row * 10 + if (i < 3) 0 else 1, row * 100 + i)
            }
        }
        val result = read(original.copy(glyphs = base + body))
        assertEquals(listOf(1, 2), result.lessons.map { it.period })
        assertEquals(List(2) { TimetableLessonNames(names[0], names[1], names[2]) }, result.lessons.map { it.names })
        val reversed = body.map { if (it.sourceLine == 0) it.copy(sourceOrder = it.sourceOrder!! + 10) else it }
        val error = assertFailsWith<PDFParseError> { read(original.copy(glyphs = base + reversed)) }
        assertEquals(PDFParseError.Stage.fragmentOverlap, error.stage)
        assertEquals(1, error.cell?.classRow)
    }

    @Test
    fun equalSubdivisionsKeepBothSharedClassMemberships() {
        for (right in listOf(580.0, 620.0, 660.0, 740.0)) {
            val original = page {
                ruleAt(100.0, 10.0, 1100.0)
                ruleAt(160.0, 10.0, 140.0)
                ruleAt(160.0, right)
                ruleAt(120.0, 140.0, 180.0)
                ruleAt(140.0, 140.0, 180.0)
                ruleAt(180.0, 180.0, right)
                ruleAt(200.0, 180.0, right)
                label("架空科目A", 184.0, 140.0)
                label("架空科目B", 144.0, 180.0)
            }
            val result = read(original.copy(lines = original.lines.filterNot { it.y1 == 160.0 && it.x2 == 1100.0 }))
            assertEquals(10, result.lessons.size)
            for ((subject, periods) in listOf("架空科目A" to listOf(5, 6), "架空科目B" to listOf(3, 4))) {
                val lessons = result.lessons.filter { it.names.subject == subject }
                assertEquals(mapOf("1_ZZ" to periods, "2_YY" to periods), lessons.groupBy({ it.className }, { it.period }))
                assertEquals(List(4) { 1 }, lessons.map { it.weekday })
            }
        }
    }

    @Test
    fun interruptedBottomAndNoteBorderDoNotJoinTheLastClass() {
        val original = page {
            ruleAt(100.0, 10.0, 1100.0)
            label("架空科目Z", 264.0, 232.0)
            label("架空注記", 480.0, 292.0)
            ruleAt(280.0, 10.0, 188.75)
            ruleAt(280.0, 191.25)
            ruleAt(284.0, 100.0, 188.75)
            ruleAt(284.0, 191.25)
            ruleAt(300.0, 100.0)
            for (x in listOf(100.0, 900.0)) rule(x, 280.0, x, 300.0)
        }
        val lines = original.lines.filterNot { it.horizontal && it.y1 == 280.0 && it.x2 == 1100.0 }.map {
            if (it.vertical && it.y1 == 100.0 && it.x1 in 140.0..860.0) it.copy(y2 = 220.0) else it
        }
        val result = read(original.copy(lines = lines))
        assertEquals(42, result.lessons.size)
        val last = result.lessons.filter { it.className == "AI_3" }
        assertEquals((1..5).flatMap { day -> (1..8).map { day to it } }, last.map { it.weekday to it.period })
        assertEquals(List(40) { TimetableLessonNames("架空科目Z") }, last.map { it.names })
    }
}
