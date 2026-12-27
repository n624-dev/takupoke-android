package jp.n624.takupoke.core.special

import jp.n624.takupoke.core.pdf.PDFGlyph
import jp.n624.takupoke.core.pdf.PDFPageLayout
import jp.n624.takupoke.core.pdf.PDFRule

/** Draws text one glyph per character and records rules. */
internal class SpecialDrawing(private val ordered: Boolean) {
    private val glyphs = mutableListOf<PDFGlyph>()
    private val lines = mutableListOf<PDFRule>()
    private var line = 0

    fun write(text: String, x: Double, y: Double, step: Double, height: Double) {
        text.forEachIndexed { index, character ->
            glyphs += PDFGlyph(
                text = character.toString(), x = x + index * step, y = y, width = step, height = height,
                sourceLine = line.takeIf { ordered }, sourceOrder = glyphs.size.takeIf { ordered },
            )
        }
        line += 1
    }

    fun rule(x1: Double, y1: Double, x2: Double, y2: Double) {
        lines += PDFRule(x1, y1, x2, y2)
    }

    fun page(width: Double, height: Double) =
        PDFPageLayout(width = width, height = height, glyphs = glyphs.toList(), lines = lines.toList())
}

internal fun PDFPageLayout.adding(
    text: String,
    x: Double,
    y: Double,
    step: Double = 3.0,
    height: Double = 4.0,
    line: Int? = null,
    order: Int = 0,
): PDFPageLayout {
    val added = text.mapIndexed { index, character ->
        PDFGlyph(
            text = character.toString(), x = x + index * step, y = y, width = step, height = height,
            sourceLine = line, sourceOrder = if (line == null) null else order + index,
        )
    }
    return copy(glyphs = glyphs + added)
}

internal fun PDFPageLayout.withoutGlyphs(remove: (PDFGlyph) -> Boolean) = copy(glyphs = glyphs.filterNot(remove))
internal fun PDFPageLayout.withoutLines(remove: (PDFRule) -> Boolean) = copy(lines = lines.filterNot(remove))

/** Independently invented small tables, unrelated to any school document. */
internal object SpecialScheduleFixtures {
    fun flexibleExamPage(
        classes: List<String>,
        days: List<Int>,
        declaredPages: Int? = null,
        dateLabels: List<String>? = null,
    ): PDFPageLayout {
        val drawing = SpecialDrawing(ordered = true)
        fun write(text: String, x: Double, y: Double) = drawing.write(text, x, y, step = 3.0, height = 4.0)
        write("令和8年度 試験時間割", 20.0, 20.0)
        if (declaredPages != null) write("全${declaredPages}ページ", 20.0, 36.0)
        for ((column, name) in classes.withIndex()) {
            write(name, 170.0 + column * 240, 110.0)
            for (period in 0 until 6) write("${period + 1}", 108.0 + (column * 6 + period) * 40, 150.0)
        }
        val bottom = 170.0 + days.size * 45
        val right = 90.0 + classes.size * 240
        for (i in 0..classes.size * 6) drawing.rule(90.0 + i * 40, 170.0, 90.0 + i * 40, bottom)
        drawing.rule(0.0, 170.0, 0.0, bottom)
        for (i in 0..days.size) drawing.rule(0.0, 170.0 + i * 45, right, 170.0 + i * 45)
        for ((row, day) in days.withIndex()) {
            val y = 182.0 + row * 45
            write(dateLabels?.get(row) ?: "4月${day}日", 12.0, y)
            for (column in classes.indices) {
                val x = 94.0 + column * 240
                write("架空科目甲", x, y)
                write("架空教員乙", x, y + 9)
                write("架空教室丙", x, y + 18)
            }
        }
        for (p in 1..6) write("${p}時限目${p + 7}:00~${p + 7}:40", 20.0, 480.0 + p * 16)
        return drawing.page(width = maxOf(850.0, right + 20), height = 650.0)
    }

    val examTimes = listOf("8:50~9:35", "9:50~10:35", "10:50~11:35", "11:50~12:35", "13:20~14:05", "14:20~15:05")

    private val examClasses = listOf(
        listOf("1-1", "1-2", "1-3"), listOf("2-CN", "2-ES", "2-IT"), listOf("3-CN", "3-ES", "3-IT"),
        listOf("4-CN", "4-ES", "4-IT"), listOf("5-CN", "5-ES", "5-IT"), listOf("1年", "2年"),
    )

    /** One of six pages with seventeen classes in total. */
    fun examPage(
        number: Int,
        mergedFirstTwo: Boolean = false,
        times: List<String> = examTimes,
        separateContinuousExam: Boolean = false,
    ): PDFPageLayout {
        val drawing = SpecialDrawing(ordered = true)
        fun write(text: String, x: Double, y: Double, step: Double = 4.0, height: Double = 8.0) =
            drawing.write(text, x, y, step, height)
        val labels = examClasses[number - 1]
        write("令和8年度 試験時間割", 20.0, 20.0)
        for ((column, label) in labels.withIndex()) {
            write(label, 200.0 + column * 240, 70.0)
            for (period in 0 until 6) write("${period + 1}", 118.0 + (column * 6 + period) * 40, 100.0)
        }
        for (index in 0..labels.size * 6) {
            val x = 100.0 + index * 40
            drawing.rule(x, if (mergedFirstTwo && index == 1) 150.0 else 110.0, x, 310.0)
        }
        drawing.rule(0.0, 110.0, 0.0, 310.0)
        for (index in 0..5) drawing.rule(0.0, 110.0 + index * 40, 100.0 + labels.size * 240, 110.0 + index * 40)
        for (index in 0 until 5) {
            val y = 126.0 + index * 40
            write("4月${index + 1}日", 16.0, y)
            for (column in labels.indices) {
                if (separateContinuousExam && number == 1 && index == 0 && column == 0) {
                    for (x in listOf(146.0, 186.0)) {
                        write("架空科目A", x, 126.0, step = 6.0)
                        write("架空教員A", x, 136.0, step = 5.0)
                        write("架空教室A", x, 145.0, step = 5.0, height = 4.0)
                    }
                    continue
                }
                write("架空科目A", 106.0 + column * 240, y, step = 6.0)
            }
            if (index == 0 && !(separateContinuousExam && number == 1)) {
                write("架空教員A", 106.0, 136.0, step = 5.0)
                write("架空教室A", 106.0, 145.0, step = 5.0, height = 4.0)
            }
        }
        times.forEachIndexed { index, time -> write("${index + 1}時限目$time", 20.0, 470.0 + index * 15) }
        write(if (separateContinuousExam) "2・3時限連続9:20~10:40" else "1・2時限連続8:50~10:20", 300.0, 470.0)
        return drawing.page(width = 850.0, height = 600.0)
    }

    fun examPages(
        mergedFirstTwo: Boolean = false,
        times: List<String> = examTimes,
        separateContinuousExam: Boolean = false,
    ): List<PDFPageLayout> =
        (1..6).map { examPage(it, mergedFirstTwo && it == 1, times, separateContinuousExam) }

    private val returnTimes = listOf(
        "7:00~7:40", "7:50~8:30", "8:40~9:20", "9:30~10:10",
        "10:30~11:10", "11:10~11:50", "12:00~12:40", "12:40~13:20",
    )

    /** Seventeen classes and five days; the period 3 cell of 3-IT is divided by a short rule. */
    fun returnPageWithSplitCell(dateDays: List<Int> = listOf(1, 2, 3, 4, 5)): PDFPageLayout {
        val drawing = SpecialDrawing(ordered = false)
        fun write(text: String, x: Double, y: Double, step: Double = 4.0) = drawing.write(text, x, y, step, height = 4.0)
        write("令和8年度 試験返却時間割", 20.0, 20.0)
        for (day in 0 until 5) {
            write("4/${dateDays[day]}", 150.0 + day * 320, 70.0)
            for (period in 0 until 8) write("${period + 1}", 150.0 + (day * 8 + period) * 40, 100.0)
        }
        val departments = listOf("CN", "ES", "IT")
        val groups = listOf("1" to listOf("1", "2", "3")) + (2..5).map { "$it" to departments } +
            ("AI" to listOf("1", "2"))
        var row = 0
        for ((grade, classes) in groups) {
            write(grade, 30.0, 132.0 + (row + classes.size / 2) * 25)
            for (name in classes) write(name, 124.0, 132.0 + row++ * 25)
        }
        for (index in 0..40) {
            val x = 140.0 + index * 40
            drawing.rule(x, if (index == 5 || index == 13) 145.0 else 110.0, x, 545.0)
        }
        drawing.rule(110.0, 110.0, 110.0, 545.0)
        for (index in 0..17) drawing.rule(0.0, 120.0 + index * 25, 1740.0, 120.0 + index * 25)
        drawing.rule(220.0, 332.5, 260.0, 332.5)
        write("架空科目A", 222.0, 322.0, step = 3.0)
        write("架空教員A", 222.0, 327.0, step = 3.0)
        write("架空科目B", 222.0, 335.0, step = 3.0)
        write("架空教員B", 222.0, 340.0, step = 3.0)
        write("架空科目C", 502.0, 322.0, step = 3.0)
        write("架空科目D", 302.0, 130.0, step = 3.0)
        write("架空科目E", 622.0, 130.0, step = 3.0)
        write("4月${dateDays[0]}日の時間割は以下のとおりです。", 1300.0, 650.0)
        write("4月${dateDays[1]}日~${dateDays[4]}日は通常の授業日どおりの授業時間です。", 1300.0, 670.0)
        returnTimes.forEachIndexed { index, time -> write("${index + 1}時限目$time", 20.0, 775.0 + index * 15) }
        return drawing.page(width = 1800.0, height = 1000.0)
    }

    /** A second heading band inside the class cell; its lower rule leaves out periods 3 and 4. */
    fun returnPageWithColumnHeadings(heading: String = "4ｺﾏ", includeHeadings: Boolean = true): PDFPageLayout {
        val base = returnPageWithSplitCell()
        val lines = base.lines.flatMap { rule ->
            if (!rule.horizontal || rule.y1 != 120.0) return@flatMap listOf(rule)
            listOf(PDFRule(0.0, 120.0, 220.0, 120.0), PDFRule(300.0, 120.0, 1740.0, 120.0))
        }
        var page = base.copy(lines = lines + PDFRule(110.0, 110.0, 1740.0, 110.0))
        if (includeHeadings) {
            page = page.adding("3ｺﾏ", 232.0, 113.0, height = 3.0).adding(heading, 272.0, 113.0, height = 3.0)
        }
        return page.adding("架空科目L", 266.0, 126.0, height = 3.0).adding("架空教員L", 266.0, 133.0, height = 3.0)
            .adding("架空教室L", 266.0, 140.0, height = 3.0)
    }

    /** The class cell begins above a heading band that several days share. */
    fun returnPageWithMergedClassHeader(
        includeHeadings: Boolean = true,
        repeatedDays: Boolean = true,
        separator: ClosedFloatingPointRange<Double> = 140.0..1740.0,
    ): PDFPageLayout {
        val base = returnPageWithSplitCell()
        val lines = base.lines.map { rule ->
            if (!rule.horizontal || rule.y1 != 120.0) return@map rule
            PDFRule(separator.start, 120.0, separator.endInclusive, 120.0)
        }
        var page = base.copy(lines = lines + PDFRule(0.0, 110.0, 1740.0, 110.0))
        fun add(text: String, x: Double, y: Double) {
            page = page.adding(text, x, y, height = 3.0)
        }
        if (includeHeadings) {
            add("3ｺﾏ", 230.0, 113.0)
            add("4コマ目", 270.0, 113.0)
            if (repeatedDays) add("2コマ(仮想注記)", 590.0, 113.0)
        }
        add("架空追加科目", 266.0, 125.0)
        add("架空追加教員", 266.0, 132.0)
        add("架空追加教室", 266.0, 139.0)
        return page
    }

    /** A heading band with one cell for every two periods. Two of the twenty headings are other words. */
    fun returnPageWithPairedHeadings(headings: Boolean = true): PDFPageLayout {
        val base = returnPageWithMergedClassHeader(includeHeadings = false)
        var page = base.copy(lines = base.lines.map { rule ->
            if (rule.vertical && rule.y1 == 110.0 && (rule.x1 - 140) % 80 == 40.0) rule.copy(y1 = 120.0) else rule
        })
        if (headings) for (cell in 0 until 20) {
            val number = cell % 4 * 2 + 1
            val text = when (cell) {
                3, 14 -> "架空中"
                5 -> "${number}ｺﾏ(仮想注記)"
                6, 9 -> "${number}ｺﾏ（仮想注記)"
                else -> "${number}ｺﾏ"
            }
            page = page.adding(text, 150.0 + cell * 80, 112.0, height = 3.0)
        }
        return page
    }

    /** Uneven rows and merged grade cells; one class is closer to the next grade's label than to its own. */
    fun returnPageWithUnevenGradeBands(): PDFPageLayout {
        val base = returnPageWithSplitCell()
        fun stretch(y: Double) = y + (y - 445).coerceIn(0.0, 25.0)
        val subjects = listOf(14 to "架空科目甲", 15 to "架空科目乙", 16 to "架空科目丙")
        val added = subjects.flatMap { (row, subject) ->
            listOf(0 to subject, 6 to "架空教員", 11 to "架空教室").map { (offset, text) ->
                PDFGlyph(text = text, x = 150.0, y = 130.0 + row * 25 + offset, width = 18.0, height = 4.0)
            }
        }
        val glyphs = base.glyphs.map { if (it.x < 60 && it.y == 532.0) it.copy(y = it.y - 25) else it } + added
        val gradeEdges = listOf(0, 3, 6, 9, 12, 15, 17).map { 120.0 + it * 25 }
        val lines = base.lines.map {
            if (it.horizontal && it.x1 == 0.0 && it.y1 !in gradeEdges) it.copy(x1 = 110.0) else it
        }
        return base.copy(
            glyphs = glyphs.map { it.copy(y = stretch(it.y), height = stretch(it.y + it.height) - stretch(it.y)) },
            lines = lines.map { it.copy(y1 = stretch(it.y1), y2 = stretch(it.y2)) },
        )
    }
}
