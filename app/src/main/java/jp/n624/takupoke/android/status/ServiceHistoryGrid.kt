package jp.n624.takupoke.android.status

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import jp.n624.takupoke.android.shell.horizontalSizeClass
import jp.n624.takupoke.core.common.AdaptiveLayout
import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.status.ServiceStatusSnapshot

/** The day whose details are open. */
@Stable
internal class HistorySelection {
    var day by mutableStateOf<ServiceStatusSnapshot.Day?>(null)
        private set

    /** The day that was open when the current touch began. */
    private var dayAtTouch: ServiceStatusSnapshot.Day? = null

    fun close() {
        day = null
    }

    /** Every touch closes the details, also one that scrolls or presses something else. */
    fun touchDown() {
        dayAtTouch = day
        day = null
    }

    /** A tap in the grid. The day that was open stays closed, another one opens. */
    fun tap(tapped: ServiceStatusSnapshot.Day?) {
        day = tapped?.takeUnless { it.id == dayAtTouch?.id }
    }

    fun toggle(chosen: ServiceStatusSnapshot.Day) {
        day = chosen.takeUnless { it.id == day?.id }
    }

    fun hover(pointed: ServiceStatusSnapshot.Day?) {
        day = pointed
    }

    /** A day that left the history does not stay open. */
    fun keepOnly(history: List<ServiceStatusSnapshot.Day>) {
        val open = day ?: return
        day = history.firstOrNull { it.id == open.id }
    }
}

/** Sees every touch in the screen before its target does. */
internal fun Modifier.closesOnTouch(selection: HistorySelection) = pointerInput(selection) {
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            if (event.changes.any { it.changedToDownIgnoreConsumed() }) selection.touchDown()
        }
    }
}

private const val MINIMUM_DAY_WIDTH = 14.0
private const val DAY_HEIGHT = 20.0

/** Where each day lies, in dp: as many columns as fit. */
private fun historyFrames(history: List<ServiceStatusSnapshot.Day>, width: Double): List<ServiceStatusSnapshot.DayFrame> {
    val spacing = ServiceStatusSnapshot.HISTORY_SPACING_X
    val columns = ((width + spacing) / (MINIMUM_DAY_WIDTH + spacing)).toInt().coerceAtLeast(1)
    val dayWidth = (width - spacing * (columns - 1)) / columns
    return history.mapIndexed { index, day ->
        ServiceStatusSnapshot.DayFrame(
            id = day.id, x = (index % columns) * (dayWidth + spacing),
            y = (index / columns) * (DAY_HEIGHT + ServiceStatusSnapshot.HISTORY_SPACING_Y), width = dayWidth, height = DAY_HEIGHT,
        )
    }
}

/**
 * The days from the oldest on. The days are narrow, so the grid takes the taps and finds the day
 * from the position; for TalkBack and the keyboard each day is a button.
 */
@Composable
internal fun ServiceHistoryGrid(history: List<ServiceStatusSnapshot.Day>, selection: HistorySelection) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val width = maxWidth.value.toDouble()
        val frames = remember(history, width) { historyFrames(history, width) }
        val height = (frames.maxOfOrNull { it.y + it.height } ?: 0.0).dp
        Box(
            Modifier.fillMaxWidth().height(height)
                .pointerInput(history, frames) { detectTapGestures { selection.tap(dayAt(it, frames, history)) } }
                .pointerInput(history, frames) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent()
                            val mouse = event.changes.firstOrNull { it.type == PointerType.Mouse && !it.pressed } ?: continue
                            when (event.type) {
                                PointerEventType.Enter, PointerEventType.Move ->
                                    selection.hover(dayAt(mouse.position, frames, history))
                                PointerEventType.Exit -> selection.hover(null)
                            }
                        }
                    }
                },
        ) {
            history.zip(frames).forEach { (day, frame) -> HistoryCell(day, frame, selection) }
        }
    }
}

private fun Density.dayAt(
    position: Offset, frames: List<ServiceStatusSnapshot.DayFrame>, history: List<ServiceStatusSnapshot.Day>,
): ServiceStatusSnapshot.Day? {
    val id = ServiceStatusSnapshot.historyDay(position.x.toDp().value.toDouble(), position.y.toDp().value.toDouble(), frames)
    return history.firstOrNull { it.id == id }
}

@Composable
private fun HistoryCell(day: ServiceStatusSnapshot.Day, frame: ServiceStatusSnapshot.DayFrame, selection: HistorySelection) {
    val presentation = ServiceStatusSnapshot.historyPresentation(day.state)
    val open = selection.day?.id == day.id
    val shape = RoundedCornerShape(3.dp)
    val description = tr("%@：%@", JapaneseDateDisplay.full(day.date), presentation.title)
    val hint = tr("その日の状態と停止時間を表示します。")
    Box(
        Modifier.offset(frame.x.dp, frame.y.dp).size(frame.width.dp, frame.height.dp)
            .background(presentation.color, shape)
            .then(if (open) Modifier.border(2.dp, MaterialTheme.colorScheme.onSurface, shape) else Modifier)
            .testTag("status-monitor-day-${day.id}")
            .semantics {
                contentDescription = description
                role = Role.Button
                selected = open
                onClick(hint) {
                    selection.toggle(day)
                    true
                }
            },
    ) {
        if (open) DayDetailPopup(day, selection)
    }
}

/** Beside the day, or in a sheet for large text on a narrow screen. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DayDetailPopup(day: ServiceStatusSnapshot.Day, selection: HistorySelection) {
    val density = LocalDensity.current
    if (density.fontScale >= 1.5f && horizontalSizeClass() == AdaptiveLayout.SizeClass.compact) {
        ModalBottomSheet(onDismissRequest = selection::close) { DayDetail(day, Modifier.padding(bottom = 24.dp)) }
        return
    }
    val gap = with(density) { 6.dp.roundToPx() }
    // Not focusable: the other days stay tappable while the details are open.
    Popup(popupPositionProvider = remember(gap) { BesideDay(gap) }) {
        Surface(
            shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHighest, shadowElevation = 6.dp,
        ) { DayDetail(day, Modifier.widthIn(min = 240.dp, max = 340.dp)) }
    }
}

/** Below the day, or above it when there is no room, inside the window. */
private class BesideDay(private val gap: Int) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize,
    ): IntOffset {
        val x = anchorBounds.center.x - popupContentSize.width / 2
        val below = anchorBounds.bottom + gap
        val y = if (below + popupContentSize.height <= windowSize.height) below else anchorBounds.top - gap - popupContentSize.height
        return IntOffset(
            x.coerceIn(0, (windowSize.width - popupContentSize.width).coerceAtLeast(0)), y.coerceAtLeast(0),
        )
    }
}

@Composable
private fun DayDetail(day: ServiceStatusSnapshot.Day, modifier: Modifier) = Column(
    modifier.padding(16.dp).testTag("status-monitor-day-detail-${day.id}")
        .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
    verticalArrangement = Arrangement.spacedBy(6.dp),
) {
    Text(JapaneseDateDisplay.fullWithWeekday(day.date), style = MaterialTheme.typography.titleMedium)
    StatusLabel(ServiceStatusSnapshot.historyPresentation(day.state))
    Text("${tr("停止時間")}  ${JapaneseDateDisplay.duration(day.downtime ?: 0.0)}")
    Text("${tr("メンテナンス時間")}  ${JapaneseDateDisplay.duration(day.maintenance ?: 0.0)}")
}
