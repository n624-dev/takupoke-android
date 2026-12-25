package jp.n624.takupoke.android.shell

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import jp.n624.takupoke.core.common.AdaptiveLayout
import jp.n624.takupoke.core.common.LayoutRect
import jp.n624.takupoke.core.common.LayoutSize
import jp.n624.takupoke.core.common.TimetablePaneArrangement
import kotlin.math.roundToInt

/** `regular` from 600 dp of window width. */
@Composable
fun horizontalSizeClass(): AdaptiveLayout.SizeClass =
    if (LocalConfiguration.current.screenWidthDp >= 600) AdaptiveLayout.SizeClass.regular else AdaptiveLayout.SizeClass.compact

/** The active fold in window coordinates (px): half-opened, or a hinge that hides content. */
@Composable
private fun windowFold(): android.graphics.Rect? {
    val activity = LocalActivity.current ?: return null
    val fold by produceState<android.graphics.Rect?>(null, activity) {
        WindowInfoTracker.getOrCreate(activity).windowLayoutInfo(activity).collect { info ->
            value = info.displayFeatures.filterIsInstance<FoldingFeature>()
                .firstOrNull { it.state == FoldingFeature.State.HALF_OPENED || it.isSeparating }?.bounds
        }
    }
    return fold
}

/** Gives [content] its size and the active fold in its own coordinates, both in dp. */
@Composable
private fun FoldReader(modifier: Modifier, content: @Composable (LayoutSize, LayoutRect?) -> Unit) {
    val density = LocalDensity.current.density.toDouble()
    val fold = windowFold()
    var position by remember { mutableStateOf(Offset.Zero) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    Box(
        modifier.onGloballyPositioned {
            position = it.positionInWindow()
            size = it.size
        },
    ) {
        val rect = fold?.let {
            LayoutRect((it.left - position.x) / density, (it.top - position.y) / density, it.width() / density, it.height() / density)
        }
        content(LayoutSize(size.width / density, size.height / density), rect)
    }
}

/** Hands its content the vertical fold crossing it, if any, so a bar can keep each control on one side. */
@Composable
fun VerticalFoldReader(modifier: Modifier = Modifier, content: @Composable (LayoutRect?) -> Unit) =
    FoldReader(modifier) { size, fold -> content(AdaptiveLayout.verticalFold(fold, size.width)) }

/** Lays out the timetable and its side pane for the window and the fold. */
@Composable
fun TimetableAdaptiveContainer(
    usesPane: Boolean,
    onPaneShown: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    main: @Composable (TimetablePaneArrangement) -> Unit,
    pane: @Composable (TimetablePaneArrangement) -> Unit,
) = FoldReader(modifier.fillMaxSize()) { size, fold ->
    val arrangement = TimetablePaneArrangement.resolve(usesPane, size, fold)
    LaunchedEffect(arrangement.showsPane) { onPaneShown(arrangement.showsPane) }
    val density = LocalDensity.current.density
    Layout(
        content = {
            Box(Modifier.fillMaxSize()) { main(arrangement) }
            if (arrangement.showsPane) {
                Box(Modifier.fillMaxSize()) {
                    pane(arrangement)
                    if (arrangement is TimetablePaneArrangement.SideBySide) VerticalDivider(Modifier.fillMaxHeight())
                }
            }
        },
        modifier = Modifier.fillMaxSize(),
    ) { measurables, constraints ->
        fun Double.px() = (this * density).roundToInt()
        val frames = arrangement.frames(LayoutSize(constraints.maxWidth / density.toDouble(), constraints.maxHeight / density.toDouble()))
        val placed = measurables.zip(listOfNotNull(frames.first, frames.second)).map { (measurable, frame) ->
            measurable.measure(Constraints.fixed(frame.width.px(), frame.height.px())) to frame
        }
        layout(constraints.maxWidth, constraints.maxHeight) {
            placed.forEach { (placeable, frame) -> placeable.placeRelative(frame.x.px(), frame.y.px()) }
        }
    }
}
