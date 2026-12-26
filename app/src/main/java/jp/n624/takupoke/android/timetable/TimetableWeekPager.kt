package jp.n624.takupoke.android.timetable

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import java.time.LocalDate
import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.timetable.WeekEdgePull
import kotlin.math.abs
import kotlin.math.roundToInt

/** The part of a pull that the page follows, so that the neighbouring week appears at the edge. */
private const val RUBBER = 0.4f
private const val SLIDE_MILLIS = 250

/**
 * Shows the selected week and keeps its neighbours ready beside it.
 *
 * A week that is wider than the screen scrolls first. What is left of the drag at an edge pulls the next
 * week in, and releasing it past [WeekEdgePull.threshold] moves there.
 */
@Composable
fun TimetableWeekPager(
    week: LocalDate,
    bounds: ClosedRange<LocalDate>,
    onWeek: (LocalDate) -> Unit,
    accent: Color,
    modifier: Modifier = Modifier,
    page: @Composable (week: LocalDate, displayed: Boolean, resetScroll: Boolean) -> Unit,
) {
    val currentWeek by rememberUpdatedState(week)
    val currentBounds by rememberUpdatedState(bounds)
    val currentOnWeek by rememberUpdatedState(onWeek)
    val motion = remember {
        WeekPagerMotion(week, { days -> currentWeek.plusDays(days.toLong()).takeIf { it in currentBounds } }, { currentOnWeek(it) })
    }
    motion.threshold = with(LocalDensity.current) { WeekEdgePull.threshold.toFloat().dp.toPx() }

    // The neighbours follow after the first frame, so that opening the tab only waits for the shown week.
    var neighborsReady by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        withFrameNanos { }
        neighborsReady = true
    }
    LaunchedEffect(week) { motion.arrive(week) }

    val settled = motion.settled
    val atRest by remember(week) { derivedStateOf { motion.atRest(week) } }
    val neighbors = if (neighborsReady) listOf(week.plusDays(-7), week.plusDays(7)).filter { it in bounds } else emptyList()
    val weeks = (neighbors + week + settled).distinct()
    Box(
        modifier
            .fillMaxWidth()
            .onGloballyPositioned { motion.visible = it.boundsInWindow().translate(-it.positionInWindow()) },
    ) {
        Layout(
            content = {
                for (shown in weeks) key(shown) {
                    val displayed = shown == week
                    Box(if (displayed) Modifier else Modifier.clearAndSetSemantics { }) {
                        page(shown, displayed, !displayed && atRest)
                    }
                }
            },
            modifier = Modifier.clipToBounds().animateContentSize(tween(200)).nestedScroll(motion.connection),
        ) { measurables, constraints ->
            val width = constraints.maxWidth
            motion.width = width.toFloat()
            val placeables = measurables.map { it.measure(Constraints(minWidth = width, maxWidth = width)) }
            // A week of another height gets it when the slide has ended.
            layout(width, placeables[weeks.indexOf(settled)].height) {
                placeables.forEachIndexed { index, placeable ->
                    placeable.placeWithLayer(IntOffset.Zero) { translationX = motion.offset(weeks[index]) }
                }
            }
        }
        val pull = motion.pull
        val destination = if (pull == 0f) null else motion.destination(if (pull > 0) -7 else 7)
        if (destination != null) {
            WeekPullBadge(destination, pull > 0, minOf(1f, abs(pull) / motion.threshold), accent, motion.visible)
        }
    }
}

private class WeekPagerMotion(
    initial: LocalDate,
    val destination: (days: Int) -> LocalDate?,
    private val onWeek: (LocalDate) -> Unit,
) {
    var threshold = 1f
    var width = 0f
    var visible by mutableStateOf(Rect.Zero)

    /** The finger's distance past an edge; positive towards the previous week. */
    var pull by mutableFloatStateOf(0f)
        private set

    /** The week the pages rest on. It stays the earlier one until a slide has ended. */
    var settled by mutableStateOf(initial)
        private set
    private val origin = initial
    /** In weeks from [origin]. */
    private val slide = Animatable(0f)

    private fun index(week: LocalDate) = (week.toEpochDay() - origin.toEpochDay()) / 7f

    fun offset(week: LocalDate): Float = (index(week) - slide.value) * width + pull * RUBBER

    fun atRest(week: LocalDate): Boolean = pull == 0f && !slide.isRunning && slide.value == index(week)

    suspend fun arrive(week: LocalDate) {
        pull = 0f
        val target = index(week)
        if (target != slide.value && abs(target - slide.value) < 2f) {
            settled = origin.plusDays(slide.value.roundToInt() * 7L)
            slide.animateTo(target, tween(SLIDE_MILLIS, easing = FastOutSlowInEasing))
        } else {
            // Only a neighbouring week is prepared beside the shown one.
            slide.snapTo(target)
        }
        settled = week
    }

    private suspend fun release() {
        val distance = pull
        val target = destination(if (distance > 0) -7 else 7)
        // The slide starts where the pages are now.
        if (width > 0) slide.snapTo(slide.value - distance * RUBBER / width)
        pull = 0f
        if (abs(distance) >= threshold && target != null) onWeek(target)
        else arrive(destination(0) ?: settled)
    }

    val connection = object : NestedScrollConnection {
        override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
            // Moving back takes the pull away before the week itself scrolls again.
            if (source != NestedScrollSource.UserInput || pull * available.x >= 0) return Offset.Zero
            val used = if (pull > 0) maxOf(available.x, -pull) else minOf(available.x, -pull)
            pull += used
            return Offset(used, 0f)
        }

        override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
            if (source != NestedScrollSource.UserInput || available.x == 0f) return Offset.Zero
            if (destination(if (available.x > 0) -7 else 7) == null) return Offset.Zero
            pull += available.x
            return Offset(available.x, 0f)
        }

        override suspend fun onPreFling(available: Velocity): Velocity {
            if (pull == 0f) return Velocity.Zero
            release()
            return available
        }
    }
}

/** Where a pull leads and how far it still has to go. */
@Composable
private fun WeekPullBadge(date: LocalDate, previous: Boolean, progress: Float, accent: Color, visible: Rect) {
    val ready = progress >= 1f
    val title = when {
        previous -> if (ready) tr("離すと前週へ") else tr("前週")
        else -> if (ready) tr("離すと翌週へ") else tr("翌週")
    }
    val shape = RoundedCornerShape(14.dp)
    Layout(
        content = {
            Column(
                Modifier
                    .shadow(4.dp, shape)
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest, shape)
                    .padding(horizontal = 10.dp, vertical = 7.dp)
                    // The buttons and the calendar are the ways to change the week with TalkBack.
                    .clearAndSetSemantics { testTag = "timetable-week-pull" },
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(contentAlignment = Alignment.Center) {
                    CircularProgressIndicator({ progress }, Modifier.size(27.dp), color = accent, strokeWidth = 3.dp)
                    Text(if (previous) "‹" else "›", color = accent, fontWeight = FontWeight.Bold)
                }
                Text(title, style = MaterialTheme.typography.labelMedium)
                Text("${JapaneseDateDisplay.numeric(date)}〜", style = MaterialTheme.typography.labelMedium)
            }
        },
    ) { measurables, constraints ->
        val badge = measurables.first().measure(Constraints(maxWidth = constraints.maxWidth))
        // Takes no space of its own: the badge lies over the part of the week that is on the screen.
        layout(0, 0) {
            val margin = 10.dp.roundToPx()
            val x = if (previous) margin else constraints.maxWidth - badge.width - margin
            badge.place(x, (visible.center.y - badge.height / 2f).roundToInt().coerceAtLeast(0))
        }
    }
}
