package jp.n624.takupoke.core.common

import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

data class LayoutSize(val width: Double, val height: Double)

data class LayoutRect(val x: Double, val y: Double, val width: Double, val height: Double) {
    val minX get() = x
    val minY get() = y
    val maxX get() = x + width
    val maxY get() = y + height
}

/** Layout decisions for tablets and foldables, from the window size only (dp), never the device model. */
object AdaptiveLayout {
    @Suppress("EnumEntryName")
    enum class SizeClass { compact, regular }

    /** The side pane (changes, or the selected lesson) is shown only in a wide window; otherwise sheets are used. */
    fun usesTimetablePane(horizontal: SizeClass?): Boolean = horizontal == SizeClass.regular

    /** A fold running down a view of [width] (book posture), or null for a horizontal fold or one outside the view. */
    fun verticalFold(fold: LayoutRect?, width: Double): LayoutRect? =
        fold?.takeIf { it.height > it.width && it.minX > 0 && it.maxX < width }

    const val minimumLinkColumnWidth = 300.0
    const val maximumLinkColumns = 4

    /** Link rows in columns: one in compact width, otherwise up to four; an even count at a vertical fold. */
    fun linkColumns(horizontal: SizeClass?, width: Double, verticalFold: Boolean): Int {
        if (horizontal != SizeClass.regular || !width.isFinite() || width <= 0) return 1
        val columns = min(maximumLinkColumns, max(1, floor(width / minimumLinkColumnWidth).toInt()))
        if (!verticalFold || columns % 2 == 0) return columns
        return if (columns == 1) 2 else columns - 1
    }
}

/** How the timetable and its side pane share the window. */
sealed interface TimetablePaneArrangement {
    /** The timetable alone; details open in sheets. */
    data object Single : TimetablePaneArrangement

    /** Flat display: the pane on the trailing side. */
    data class SideBySide(val paneWidth: Double) : TimetablePaneArrangement

    /** Folded like a book: the timetable before the fold, the pane after it. */
    data class Book(val mainWidth: Double, val gap: Double) : TimetablePaneArrangement

    /** Folded like a laptop: the timetable above the fold, the controls and pane below it. */
    data class Tabletop(val mainHeight: Double, val gap: Double) : TimetablePaneArrangement

    val showsPane: Boolean get() = this != Single
    val controlsInPane: Boolean get() = this is Tabletop
    val paneTakesTrailingEdge: Boolean get() = this is SideBySide || this is Book

    /** Frames of the timetable and the pane inside a container of [size]. */
    fun frames(size: LayoutSize): Pair<LayoutRect, LayoutRect?> = when (this) {
        Single -> LayoutRect(0.0, 0.0, size.width, size.height) to null
        is SideBySide -> {
            val main = max(0.0, size.width - paneWidth)
            LayoutRect(0.0, 0.0, main, size.height) to LayoutRect(main, 0.0, paneWidth, size.height)
        }
        is Book -> LayoutRect(0.0, 0.0, mainWidth, size.height) to
            LayoutRect(mainWidth + gap, 0.0, max(0.0, size.width - mainWidth - gap), size.height)
        is Tabletop -> LayoutRect(0.0, 0.0, size.width, mainHeight) to
            LayoutRect(0.0, mainHeight + gap, size.width, max(0.0, size.height - mainHeight - gap))
    }

    companion object {
        const val minimumPaneWidth = 320.0
        const val maximumPaneWidth = 420.0

        /** [division] is the frame of the active fold in the container's coordinates, if any. */
        fun resolve(usesPane: Boolean, size: LayoutSize, division: LayoutRect?): TimetablePaneArrangement {
            if (!usesPane || size.width <= 0 || size.height <= 0) return Single
            if (division != null && (division.width > 0 || division.height > 0)) {
                if (division.height > division.width && division.minX > 0 && division.maxX < size.width) {
                    return Book(division.minX, division.width)
                }
                if (division.width >= division.height && division.minY > 0 && division.maxY < size.height) {
                    return Tabletop(division.minY, division.height)
                }
            }
            val pane = min(maximumPaneWidth, max(minimumPaneWidth, floor(size.width * 0.36 + 0.5)))
            // Too narrow for both: keep the timetable whole.
            return if (size.width - pane >= minimumPaneWidth) SideBySide(pane) else Single
        }
    }
}
