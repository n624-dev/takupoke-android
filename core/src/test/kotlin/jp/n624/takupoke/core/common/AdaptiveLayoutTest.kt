package jp.n624.takupoke.core.common

import jp.n624.takupoke.core.common.AdaptiveLayout.SizeClass
import jp.n624.takupoke.core.common.TimetablePaneArrangement.Book
import jp.n624.takupoke.core.common.TimetablePaneArrangement.SideBySide
import jp.n624.takupoke.core.common.TimetablePaneArrangement.Single
import jp.n624.takupoke.core.common.TimetablePaneArrangement.Tabletop
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AdaptiveLayoutTest {
    private fun resolve(width: Int, height: Int, fold: LayoutRect? = null, usesPane: Boolean = true) =
        TimetablePaneArrangement.resolve(usesPane, LayoutSize(width.toDouble(), height.toDouble()), fold)

    @Test fun flatWindowsPlaceThePaneOnTheTrailingSide() {
        assertEquals(SideBySide(420.0), resolve(1180, 820))
        assertEquals(SideBySide(320.0), resolve(820, 1180))
        assertEquals(SideBySide(320.0), resolve(700, 980))
        val (main, pane) = SideBySide(420.0).frames(LayoutSize(1180.0, 820.0))
        assertEquals(LayoutRect(0.0, 0.0, 760.0, 820.0), main)
        assertEquals(LayoutRect(760.0, 0.0, 420.0, 820.0), pane)
    }

    @Test fun compactOrNarrowWindowsKeepTheTimetableAlone() {
        assertEquals(Single, resolve(1180, 820, usesPane = false))
        assertEquals(Single, resolve(600, 800))
        assertEquals(Single, resolve(0, 0))
        assertNull(Single.frames(LayoutSize(390.0, 844.0)).second)
        assertFalse(Single.showsPane)
        assertTrue(AdaptiveLayout.usesTimetablePane(SizeClass.regular))
        assertFalse(AdaptiveLayout.usesTimetablePane(SizeClass.compact))
        assertFalse(AdaptiveLayout.usesTimetablePane(null))
    }

    @Test fun aBookFoldSplitsAtTheFold() {
        val fold = LayoutRect(478.0, 0.0, 24.0, 700.0)
        val arrangement = resolve(980, 700, fold)
        assertEquals(Book(478.0, 24.0), arrangement)
        val (main, pane) = arrangement.frames(LayoutSize(980.0, 700.0))
        assertEquals(fold.minX, main.maxX)
        assertEquals(fold.maxX, pane?.minX)
        assertEquals(980.0, pane?.maxX)
        assertFalse(arrangement.controlsInPane)
        assertTrue(arrangement.paneTakesTrailingEdge)
    }

    @Test fun aTabletopFoldPutsTheControlsBelow() {
        val arrangement = resolve(700, 980, LayoutRect(0.0, 478.0, 700.0, 24.0))
        assertEquals(Tabletop(478.0, 24.0), arrangement)
        assertTrue(arrangement.controlsInPane)
        assertFalse(arrangement.paneTakesTrailingEdge)
        val (main, pane) = arrangement.frames(LayoutSize(700.0, 980.0))
        assertEquals(478.0, main.maxY)
        assertEquals(502.0, pane?.minY)
        assertEquals(980.0, pane?.maxY)
    }

    @Test fun aFoldOutsideTheContainerIsIgnored() {
        assertEquals(SideBySide(353.0), resolve(980, 700, LayoutRect(-30.0, 0.0, 24.0, 700.0)))
        assertEquals(Single, resolve(980, 700, LayoutRect(478.0, 0.0, 24.0, 700.0), usesPane = false))
        val vertical = LayoutRect(478.0, 0.0, 24.0, 700.0)
        assertEquals(vertical, AdaptiveLayout.verticalFold(vertical, 980.0))
        assertNull(AdaptiveLayout.verticalFold(LayoutRect(0.0, 478.0, 700.0, 24.0), 700.0))
        assertNull(AdaptiveLayout.verticalFold(LayoutRect(990.0, 0.0, 24.0, 700.0), 980.0))
        assertNull(AdaptiveLayout.verticalFold(null, 980.0))
    }

    @Test fun linkRowsUseColumnsOnlyInWideWindows() {
        fun columns(size: SizeClass?, width: Double, fold: Boolean = false) = AdaptiveLayout.linkColumns(size, width, fold)
        assertEquals(1, columns(SizeClass.compact, 1180.0))
        assertEquals(1, columns(null, 1180.0))
        assertEquals(listOf(1, 2, 3, 4, 4), listOf(0.0, 700.0, 1000.0, 1366.0, 2000.0).map { columns(SizeClass.regular, it) })
        assertEquals(2, columns(SizeClass.regular, 1000.0, true))
        assertEquals(2, columns(SizeClass.regular, 280.0, true))
    }
}
