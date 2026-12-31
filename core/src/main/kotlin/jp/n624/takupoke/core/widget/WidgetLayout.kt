package jp.n624.takupoke.core.widget

import jp.n624.takupoke.core.personal.PersonalEventColor

/**
 * What a widget draws, decided before it is drawn: Android's widgets cannot measure text or try another layout while
 * drawing. Text sizes are in sp, all other lengths in dp.
 */
sealed interface WidgetNode

enum class WidgetTextWeight { regular, medium, semibold, bold }

enum class WidgetTextColor { primary, secondary, changed }

data class WidgetText(
    val text: String,
    val size: Double,
    val weight: WidgetTextWeight = WidgetTextWeight.regular,
    val color: WidgetTextColor = WidgetTextColor.primary,
    val maxLines: Int = 1,
    val centered: Boolean = false,
    /** At the end of its fixed width. */
    val atEnd: Boolean = false,
    /** Drawn paler: the lesson or event is over. */
    val ended: Boolean = false,
    /** A fixed width, so that columns line up. */
    val width: Double? = null,
    /** Space before the text. */
    val indent: Double = 0.0,
    /** What TalkBack reads instead of the text. */
    val label: String? = null,
) : WidgetNode

/** Marks a changed lesson in a one-line row. */
data class WidgetChangedSymbol(val size: Double, val ended: Boolean = false) : WidgetNode

/** A calendar's color, in the middle of `width`. */
data class WidgetDot(val color: PersonalEventColor?, val size: Double, val width: Double, val ended: Boolean = false) : WidgetNode

data class WidgetSpace(val height: Double) : WidgetNode

/** A thin line between rows or panes. */
data class WidgetLine(val width: Double, val height: Double) : WidgetNode {
    companion object {
        const val thickness = 1.0
    }
}

/** A place of a fixed size with its child in the middle of the height or at its top. */
data class WidgetPlace(val child: WidgetNode, val width: Double, val height: Double, val atTop: Boolean = false) : WidgetNode

data class WidgetRow(
    val children: List<WidgetNode>,
    val spacing: Double = 0.0,
    /** The child that takes the width the others leave. */
    val fill: Int? = null,
    /** Whether the filling child stands at the end of its width. */
    val fillAtEnd: Boolean = false,
    /** Lines up the lower edges instead of the middles. */
    val bottom: Boolean = false,
    val label: String? = null,
) : WidgetNode

data class WidgetColumn(val children: List<WidgetNode>, val spacing: Double = 0.0, val label: String? = null) : WidgetNode

/** A filled rounded box of a fixed size. */
data class WidgetCard(val child: WidgetNode, val width: Double, val height: Double, val padding: Double) : WidgetNode

/** Boxes at fixed places, drawn in their order. */
data class WidgetGrid(val width: Double, val height: Double, val boxes: List<WidgetBox>) : WidgetNode

data class WidgetBox(
    val x: Double,
    val y: Double,
    val width: Double,
    val height: Double,
    val content: WidgetNode? = null,
    val shape: WidgetShape = WidgetShape.None,
    val label: String? = null,
)

sealed interface WidgetShape {
    data object None : WidgetShape
    data class Card(val changed: Boolean) : WidgetShape

    /** An opaque box in a calendar's color, with or without its outline. */
    data class Event(val color: PersonalEventColor?, val outlined: Boolean = true) : WidgetShape
    data class Frame(val color: PersonalEventColor?, val line: Double) : WidgetShape
}

/** The widths and heights of text as the home screen draws it, in dp for sizes in sp. */
interface WidgetTextMeasure {
    /** The user's text size; 1 is the standard. */
    val fontScale: Double
    fun width(text: String, size: Double, weight: WidgetTextWeight): Double
    fun lineHeight(text: String, size: Double, weight: WidgetTextWeight): Double
    fun lines(text: String, size: Double, weight: WidgetTextWeight, width: Double): Int
}

data class WidgetMeasured(
    val width: Double,
    val height: Double,
    /** Whether some text ends in 「…」 or something is wider than its place. */
    val cut: Boolean,
)

fun WidgetTextMeasure.measure(node: WidgetNode, width: Double): WidgetMeasured = when (node) {
    is WidgetText -> measureText(node, width)
    is WidgetChangedSymbol -> (node.size * fontScale * WidgetChangedSymbolScale).let { WidgetMeasured(it, it, cut = it > width) }
    is WidgetDot -> WidgetMeasured(node.width, node.size, cut = node.width > width)
    is WidgetSpace -> WidgetMeasured(0.0, node.height, cut = false)
    is WidgetLine -> WidgetMeasured(node.width, node.height, cut = false)
    is WidgetPlace -> {
        val child = measure(node.child, node.width)
        // A child that is too high counts with its own height, so that the whole is refused.
        WidgetMeasured(node.width, maxOf(node.height, child.height), child.cut || node.width > width + 0.5)
    }
    is WidgetRow -> measureRow(node, width)
    is WidgetColumn -> {
        val parts = node.children.map { measure(it, width) }
        val spacing = node.spacing * maxOf(0, parts.size - 1)
        WidgetMeasured(parts.maxOfOrNull { it.width } ?: 0.0, parts.sumOf { it.height } + spacing, parts.any { it.cut })
    }
    is WidgetCard -> {
        val child = measure(node.child, node.width - node.padding * 2)
        WidgetMeasured(node.width, node.height, child.cut || child.height > node.height - node.padding * 2 + 0.5)
    }
    is WidgetGrid -> WidgetMeasured(node.width, node.height, cut = node.width > width + 0.5)
}

/** The symbol is drawn a little larger than small text. */
const val WidgetChangedSymbolScale = 1.2

private fun WidgetTextMeasure.measureText(node: WidgetText, width: Double): WidgetMeasured {
    val available = maxOf(0.0, node.width ?: (width - node.indent))
    val natural = this.width(node.text, node.size, node.weight)
    val lines = when {
        natural <= available -> 1
        node.maxLines == 1 -> 2
        else -> lines(node.text, node.size, node.weight, available)
    }
    val height = lineHeight(node.text, node.size, node.weight) * lines.coerceIn(1, node.maxLines)
    return WidgetMeasured(node.indent + (node.width ?: minOf(natural, available)), height, cut = lines > node.maxLines)
}

private fun WidgetTextMeasure.measureRow(node: WidgetRow, width: Double): WidgetMeasured {
    val free = width - node.spacing * maxOf(0, node.children.size - 1)
    val fixed = node.children.filterIndexed { index, _ -> index != node.fill }.map { measure(it, free) }
    val left = free - fixed.sumOf { it.width }
    val filling = node.fill?.let { measure(node.children[it], maxOf(0.0, left)) }
    val parts = fixed + listOfNotNull(filling)
    val used = if (filling != null) width else width - left
    return WidgetMeasured(used, parts.maxOfOrNull { it.height } ?: 0.0, parts.any { it.cut } || left < -0.5)
}
