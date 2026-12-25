package jp.n624.takupoke.core.widget

import jp.n624.takupoke.core.widget.WidgetSnapshot.CountdownPhase
import jp.n624.takupoke.core.widget.WidgetSnapshot.ShownCountdown
import java.time.Instant

/** The countdowns of Home, at most three, with a large number of days. */
internal class CountdownWidgetView(
    private val measure: WidgetTextMeasure,
    private val family: WidgetFamily,
    private val width: Double,
    private val height: Double,
) {
    fun view(snapshot: WidgetSnapshot?, at: Instant): WidgetNode {
        val items = snapshot?.countdowns(at)?.take(3)
        // The days left explain themselves; only the empty widget needs its name.
        if (items.isNullOrEmpty()) return message(if (items == null) NextLessonWidgetText.stale else NextLessonWidgetText.noCountdowns)
        return when (family) {
            WidgetFamily.strip -> lines(items, 12.0)
            WidgetFamily.small -> small(items)
            WidgetFamily.medium, WidgetFamily.extraLarge -> beside(items) ?: lines(items, 17.0)
            WidgetFamily.large -> stacked(items) ?: lines(items, 17.0)
        }
    }

    private fun message(text: String): WidgetNode {
        val heading = WidgetText(NextLessonWidgetText.countdownName, 12.0, WidgetTextWeight.semibold, WidgetTextColor.secondary)
        val sentence = WidgetText(text, 15.0, color = WidgetTextColor.secondary, maxLines = 9)
        val whole = WidgetColumn(listOf(heading, sentence), 6.0)
        val choices = listOf(whole, sentence) + (3 downTo 1).map { sentence.copy(size = 12.0, maxLines = it) }
        return choices.firstOrNull { measure.measure(it, width).height <= height } ?: choices.last()
    }

    /** One line each, as many as fit; large text would be cut in cards. */
    private fun lines(items: List<ShownCountdown>, size: Double): WidgetNode {
        val rows = items.map { item ->
            WidgetRow(listOf(
                WidgetText(item.countdown.title, size, WidgetTextWeight.semibold), WidgetText(short(item.phase), size, WidgetTextWeight.semibold),
            ), 6.0, fill = 0, label = "${item.countdown.title} ${NextLessonWidgetText.phase(item.phase)}")
        }
        return (rows.size downTo 1).map { count ->
            val others = rows.size - count
            val more = if (others > 0) WidgetText(NextLessonWidgetText.moreLessons(others), 11.0, color = WidgetTextColor.secondary) else null
            WidgetColumn(rows.take(count) + listOfNotNull(more), 4.0)
        }.firstOrNull { measure.measure(it, width).height <= height } ?: rows.first()
    }

    /** The first countdown large, the others in one line each. */
    private fun small(items: List<ShownCountdown>): WidgetNode {
        val others = items.drop(1).map { item ->
            val text = WidgetText("${item.countdown.title} ${short(item.phase)}", 12.0, color = WidgetTextColor.secondary,
                label = "${item.countdown.title} ${NextLessonWidgetText.phase(item.phase)}")
            measure.shrunk(text, width, 0.7)
        }
        for (count in others.size downTo 0) {
            val below = others.take(count)
            val used = below.sumOf { measure.measure(it, width).height + 6 }
            val card = card(items[0], width, height - used, number = 44.0, least = if (count > 0) 0.7 else 0.4) ?: continue
            return if (below.isEmpty()) card else WidgetColumn(listOf(card) + below, 6.0)
        }
        return lines(items, 12.0)
    }

    private fun beside(items: List<ShownCountdown>): WidgetNode? {
        val extraLarge = family == WidgetFamily.extraLarge
        if (!extraLarge && measure.fontScale > (if (items.size == 3) 17.0 / 15 else 19.0 / 15)) return null
        val number = when {
            extraLarge -> 96.0
            items.size == 1 -> 64.0
            items.size == 2 -> 52.0
            else -> 40.0
        }
        val column = (width - gap * (items.size - 1)) / items.size
        val cards = items.map { item ->
            val content = card(item, column - 20, height - 20, number, least = 0.4) ?: return null
            WidgetCard(content, column, height, padding = 10.0)
        }
        return WidgetRow(cards, gap)
    }

    /** One layout for every row, so that rows with and without dates look the same. */
    private fun stacked(items: List<ShownCountdown>): WidgetNode? {
        val row = (height - gap * (items.size - 1)) / items.size
        val inner = width - 24
        val layouts = listOf<(ShownCountdown) -> WidgetNode?>(
            { card(it, inner, row - 24, 56.0, least = 1.0, titleLines = if (items.size == 3) 1 else 2, reservesDates = true) },
            { card(it, inner, row - 24, 36.0, least = 1.0, titleLines = 1, reservesDates = true) },
            { line(it, inner, row - 24, showsDates = true) },
            { line(it, inner, row - 24, showsDates = false) })
        for (layout in layouts) {
            val contents = items.map(layout)
            if (contents.all { it != null }) {
                return WidgetColumn(contents.filterNotNull().map { WidgetCard(it, width, row, padding = 12.0) }, gap)
            }
        }
        return null
    }

    /** The title beside the days left, which are never cut; for rows too low for a card. */
    private fun line(item: ShownCountdown, width: Double, height: Double, showsDates: Boolean): WidgetNode? {
        val days = if (showsDates) emphasized(item.phase, 36.0, width * 0.6) else WidgetText(short(item.phase), 17.0, WidgetTextWeight.semibold)
        val left = width - gap - measure.measure(days, width).width
        val title = measure.shrunk(WidgetText(item.countdown.title, 17.0, WidgetTextWeight.semibold), left, 0.7)
        val dates = if (showsDates) dates(item, left, 13.0) else null
        val node = WidgetRow(listOf(WidgetColumn(listOfNotNull(title, dates), 2.0), days), gap, fill = 0, label = spoken(item))
        return node.takeIf { measure.measure(it, width).height <= height }
    }

    /** The title, the days left with a large number (or 「今日」 and so on), and the dates; null when they do not fit. */
    private fun card(
        item: ShownCountdown, width: Double, height: Double, number: Double, least: Double,
        titleLines: Int = 2, reservesDates: Boolean = false,
    ): WidgetNode? {
        val extraLarge = family == WidgetFamily.extraLarge
        val dates = dates(item, width, if (extraLarge) 20.0 else 13.0) ?: if (reservesDates) WidgetText(" ", 13.0) else null
        for (factor in listOf(1.0, 0.85, 0.7, 0.55, 0.4).filter { it >= least }) {
            for (lines in titleLines downTo 1) {
                val text = WidgetText(item.countdown.title, if (extraLarge) 22.0 else 17.0, WidgetTextWeight.semibold, maxLines = lines)
                val title = measure.shrunk(text, width, 0.8)
                val lower = listOfNotNull(emphasized(item.phase, number * factor, width), dates)
                val used = (listOf(title) + lower).sumOf { measure.measure(it, width).height }
                if (used <= height) return WidgetColumn(listOf(title, WidgetSpace(height - used)) + lower, label = spoken(item))
            }
        }
        return null
    }

    private fun dates(item: ShownCountdown, width: Double, size: Double): WidgetText? = item.countdown.dateText?.let {
        measure.shrunk(WidgetText(it, size, color = WidgetTextColor.secondary), width, 0.6)
    }

    private fun spoken(item: ShownCountdown): String =
        listOf(item.countdown.title, NextLessonWidgetText.phase(item.phase), item.countdown.dateText.orEmpty())
            .filter { it.isNotEmpty() }.joinToString(" ")

    private fun short(phase: CountdownPhase): String =
        if (phase is CountdownPhase.Before) NextLessonWidgetText.daysLeft(phase.days) else NextLessonWidgetText.phase(phase)

    /** The days left in one line, with the number (`number` dp high, whatever the user's text size) larger than the words. */
    private fun emphasized(phase: CountdownPhase, number: Double, width: Double): WidgetNode {
        val text = short(phase)
        val size = number / measure.fontScale
        val digits = (phase as? CountdownPhase.Before)?.days?.toString()
        val at = digits?.let(text::indexOf) ?: -1
        if (digits == null || at < 0) return measure.shrunk(WidgetText(text, size * 0.6, WidgetTextWeight.bold), width, 0.3)
        fun parts(factor: Double): List<WidgetNode> {
            val words = minOf(20.0, size) * factor
            return listOf(
                WidgetText(text.take(at), words, WidgetTextWeight.semibold), WidgetText(digits, size * factor, WidgetTextWeight.bold),
                WidgetText(text.drop(at + digits.length), words, WidgetTextWeight.semibold)).filter { it.text.isNotEmpty() }
        }
        val factor = generateSequence(1.0) { it - 0.05 }.takeWhile { it > 0.3 }
            .firstOrNull { !measure.measure(WidgetRow(parts(it)), width).cut } ?: 0.3
        return WidgetRow(parts(factor), bottom = true)
    }

    private companion object {
        const val gap = 8.0
    }
}
