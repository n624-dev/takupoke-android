package jp.n624.takupoke.android.timetable

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.BreakIterator

/** A font of the grid. Its size is in dp and already contains the text scale of the system. */
data class GridFont(val size: Float, val weight: FontWeight = FontWeight.Normal) {
    val lineHeight: Float get() = size * 1.2f
}

/**
 * Measures the grid's texts in dp, with the engine that draws them.
 * The cards use one scale for the whole grid and never go below the standard size.
 */
class TimetableTextMeasurements(private val measurer: TextMeasurer, private val density: Density) {
    private data class SizeKey(val text: String, val font: GridFont, val width: Float)
    private data class FitKey(
        val text: String,
        val alternatives: List<String>,
        val font: GridFont,
        val width: Float,
        val lines: Int,
    )
    private class Size(val width: Float, val height: Float, val lines: Int)

    val scale: Float = with(density) { maxOf(1f, 11.sp.toDp().value / 11f) }

    private val sizes = HashMap<SizeKey, Size>()
    private val fitted = HashMap<FitKey, String>()

    fun font(size: Float, weight: FontWeight = FontWeight.Normal) = GridFont(size * scale, weight)

    fun style(font: GridFont): TextStyle = with(density) {
        TextStyle(
            fontSize = font.size.dp.toSp(),
            lineHeight = font.lineHeight.dp.toSp(),
            fontWeight = font.weight,
            letterSpacing = 0.sp,
            textAlign = TextAlign.Center,
        )
    }

    private fun measured(text: String, font: GridFont, width: Float): Size {
        if (sizes.size >= 4096) sizes.clear()
        return sizes.getOrPut(SizeKey(text, font, width)) {
            val wraps = width != Float.POSITIVE_INFINITY
            val limit = if (wraps) with(density) { width.coerceAtLeast(1f).dp.roundToPx() } else Constraints.Infinity
            val result = measurer.measure(text, style(font), softWrap = wraps, constraints = Constraints(maxWidth = limit))
            with(density) { Size(result.size.width.toDp().value, result.size.height.toDp().value, result.lineCount) }
        }
    }

    fun width(text: String, font: GridFont): Float = measured(text, font, Float.POSITIVE_INFINITY).width

    fun height(text: String, font: GridFont, width: Float): Float =
        maxOf(font.lineHeight, measured(text, font, width).height)

    fun fits(text: String, font: GridFont, width: Float, lines: Int): Boolean =
        if (lines == 1) width(text, font) <= width else measured(text, font, width).lines <= lines

    /** The first spelling that fits, otherwise the start of the last one with 「⋯」. */
    fun fit(text: String, alternatives: List<String>, font: GridFont, width: Float, lines: Int): String {
        if (fitted.size >= 2048) fitted.clear()
        return fitted.getOrPut(FitKey(text, alternatives, font, width, lines)) {
            (listOf(text) + alternatives).firstOrNull { fits(it, font, width, lines) }
                ?: shortened(alternatives.lastOrNull() ?: text, font, width, lines)
        }
    }

    private fun shortened(text: String, font: GridFont, width: Float, lines: Int): String {
        val ends = characterEnds(text)
        var lower = 0
        var upper = ends.lastIndex
        while (lower < upper) {
            val middle = (lower + upper + 1) / 2
            if (fits(text.substring(0, ends[middle]) + "⋯", font, width, lines)) lower = middle else upper = middle - 1
        }
        return text.substring(0, ends[lower]) + "⋯"
    }

    /** The end offsets of 0, 1, 2, ... user-visible characters. */
    private fun characterEnds(text: String): List<Int> {
        val boundaries = BreakIterator.getCharacterInstance()
        boundaries.setText(text)
        return generateSequence(boundaries.first()) { boundaries.next() }.takeWhile { it != BreakIterator.DONE }.toList()
    }
}

@Composable
fun rememberTimetableTextMeasurements(): TimetableTextMeasurements {
    val measurer = rememberTextMeasurer(cacheSize = 0)
    val density = LocalDensity.current
    return remember(measurer, density) { TimetableTextMeasurements(measurer, density) }
}
