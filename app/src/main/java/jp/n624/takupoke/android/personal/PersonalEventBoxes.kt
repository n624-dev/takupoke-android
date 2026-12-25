package jp.n624.takupoke.android.personal

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import java.time.LocalDate
import java.util.Locale
import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.common.iso8601
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.personal.PersonalEventDay
import jp.n624.takupoke.core.personal.PersonalEventGrid
import jp.n624.takupoke.core.personal.personalEventTime
import jp.n624.takupoke.core.personal.personalEventTimeSeparator

/**
 * What a day shows below its date, together one button for the whole day. All-day events are boxes. While the layer
 * is off, a timed event follows as a color dot and its start time; while it is on, it is a box over the lessons.
 */
@Composable
fun PersonalEventHeader(day: LocalDate, items: List<PersonalEventDay.Item>, showsBoxes: Boolean, open: () -> Unit) {
    val shown = if (showsBoxes) items.filter { it.minutes == null } else items
    if (shown.isEmpty()) return
    val label = tr("%@の個人予定、%lld件", JapaneseDateDisplay.monthDay(day), items.size)
    val style = MaterialTheme.typography.labelSmall
    Column(
        Modifier.fillMaxWidth()
            .testTag("personal-events-${day.iso8601}")
            .clickable(role = Role.Button, onClick = open)
            .padding(start = 2.dp, end = 2.dp, bottom = 3.dp)
            .clearAndSetSemantics { contentDescription = label },
        verticalArrangement = Arrangement.spacedBy(2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        for (item in shown) {
            val color = PersonalEventStyle.color(item.event.color)
            val minutes = item.minutes
            if (minutes != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(6.dp).background(color, CircleShape))
                    Text(PersonalEventBoxText.clock(minutes.first), style = style, maxLines = 1)
                }
            } else {
                val shape = RoundedCornerShape(5.dp)
                Text(
                    item.event.title,
                    Modifier.fillMaxWidth().background(PersonalEventStyle.fill(item.event.color), shape)
                        .border(1.dp, color, shape).padding(horizontal = 2.dp, vertical = 1.dp),
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                    style = style,
                )
            }
        }
    }
}

/**
 * What a box can show: nothing when its name does not fit the height, otherwise the name and below it the whole time
 * range on one line, the range on three lines, only the start, or no time. All lengths are in dp.
 */
internal class PersonalEventBoxText(val showsName: Boolean, val time: List<String>, val timeSize: Double) {
    companion object {
        /** The sizes of a lesson card's subject and time. */
        const val nameSize = 11.0
        const val clockSize = 8.5
        const val spacing = 1.0
        const val lineHeight = 1.2
        private const val smallestShrink = 0.85

        /** Without a leading zero, as a narrow box has no room for one. The end of a day is 24:00. */
        fun clock(minute: Int): String = String.format(Locale.ROOT, "%d:%02d", minute / 60, minute % 60)

        fun nameStyle(base: TextStyle, scale: Double, density: Density) =
            style(base, nameSize * scale, density).copy(fontWeight = FontWeight.SemiBold)

        /** [size] already contains the user's text size, so it is not scaled again. */
        fun style(base: TextStyle, size: Double, density: Density): TextStyle = base.copy(
            fontSize = with(density) { size.dp.toSp() },
            lineHeight = lineHeight.em,
            lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None),
            letterSpacing = 0.em,
            textAlign = TextAlign.Center,
        )

        fun create(
            item: PersonalEventDay.Item,
            width: Double,
            height: Double,
            scale: Double,
            measurer: TextMeasurer,
            base: TextStyle,
            density: Density,
        ): PersonalEventBoxText {
            val clock = clockSize * scale
            val nameLine = nameSize * scale * lineHeight
            val minutes = item.minutes
            val showsName = nameLine <= height + 0.5
            if (!showsName || minutes == null) return PersonalEventBoxText(showsName, emptyList(), clock)

            val clockStyle = style(base, clock, density)
            fun textWidth(text: String) =
                measurer.measure(text, clockStyle, softWrap = false, maxLines = 1).size.width / density.density.toDouble()

            fun fits(lines: List<String>, nameHeight: Double, shrink: Double = 1.0): Boolean =
                nameHeight + lines.size * (clock * lineHeight + spacing) <= height &&
                    lines.all { textWidth(it) <= width / shrink }

            val start = clock(minutes.first)
            if (minutes.isEmpty()) {
                return PersonalEventBoxText(true, if (fits(listOf(start), nameLine)) listOf(start) else emptyList(), clock)
            }
            // As on a lesson card, and shrunk a little like there before the range is split.
            val range = personalEventTime(item)
            if (fits(listOf(range), nameLine, smallestShrink)) {
                val available = width - 2 * scale
                val shrink = (available / maxOf(1.0, textWidth(range))).coerceIn(smallestShrink, 1.0)
                return PersonalEventBoxText(true, listOf(range), clock * shrink)
            }
            val constraints = Constraints(maxWidth = (width * density.density).toInt().coerceAtLeast(1))
            val whole = measurer.measure(item.event.title, nameStyle(base, scale, density), constraints = constraints)
                .size.height / density.density.toDouble()
            val lines = listOf(start, personalEventTimeSeparator(), clock(minutes.last + 1))
            val time = when {
                fits(lines, whole) -> lines
                fits(listOf(start), whole) -> listOf(start)
                else -> emptyList()
            }
            return PersonalEventBoxText(true, time, clock)
        }
    }
}

/** The corners of a lesson card. */
private const val cardRadius = 10.0

/** The least height that takes touches, because the box of a short event is only as high as its time. */
private const val touchHeight = 24.0

/**
 * The timed events of one day over its lessons, which stay where they are. Place it after the lessons in a `Box` that
 * starts at the top left of the day's column; [width] is the column's, [scale] the grid's text scale.
 */
@Composable
fun PersonalEventBoxes(day: LocalDate, boxes: List<PersonalEventGrid.Box>, width: Dp, scale: Double, open: () -> Unit) {
    val column = width.value.toDouble()
    for (box in boxes) {
        when (val style = box.style) {
            is PersonalEventGrid.Style.Filled -> FilledBox(day, box, style, column, scale, open)
            is PersonalEventGrid.Style.Frame -> FrameBox(day, box, style, frameTitles(boxes, box.y), column, scale, open)
            // In place of the lesson card's own line. The event's start is shown below the date.
            // One dp wide, with one dp between two of them.
            is PersonalEventGrid.Style.Outline -> FrameLine(box, inset = style.index * 2.0, line = 1.0, column)
        }
    }
}

/** The names of the nested frames at one height, from the outer one in. */
private fun frameTitles(boxes: List<PersonalEventGrid.Box>, y: Double): List<String> =
    boxes.mapNotNull { box -> (box.style as? PersonalEventGrid.Style.Frame)?.takeIf { box.y == y }?.let { it.index to box.item.event.title } }
        .sortedBy { it.first }.map { it.second }

/** Takes no touches, so that the lesson inside keeps its own. */
@Composable
private fun FrameLine(box: PersonalEventGrid.Box, inset: Double, line: Double, width: Double) = Box(
    Modifier.offset(inset.dp, (box.y + inset).dp)
        .size((width - inset * 2).coerceAtLeast(0.0).dp, (box.height - inset * 2).coerceAtLeast(0.0).dp)
        .border(line.dp, PersonalEventStyle.color(box.item.event.color), RoundedCornerShape((cardRadius - inset).coerceAtLeast(0.0).dp))
)

@Composable
private fun FilledBox(
    day: LocalDate,
    box: PersonalEventGrid.Box,
    style: PersonalEventGrid.Style.Filled,
    width: Double,
    scale: Double,
    open: () -> Unit,
) {
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val base = MaterialTheme.typography.bodySmall
    val laneWidth = width / style.lanes
    val text = remember(box, laneWidth, scale, base, density, personalEventTimeSeparator()) {
        PersonalEventBoxText.create(box.item, laneWidth - 4, box.height, scale, measurer, base, density)
    }
    val timeHeight = text.time.size * (text.timeSize * PersonalEventBoxText.lineHeight + PersonalEventBoxText.spacing)
    val nameLines = ((box.height - timeHeight) / (PersonalEventBoxText.nameSize * scale * PersonalEventBoxText.lineHeight)).toInt()
    // A lesson card's corners, as far as the height allows.
    val shape = RoundedCornerShape(minOf(cardRadius, box.height / 2).dp)
    val height = maxOf(box.height, touchHeight)
    Box(
        Modifier.offset((style.lane * laneWidth).dp, (box.y - (height - box.height) / 2).dp)
            .size(laneWidth.dp, height.dp)
            .eventButton(day, box.item, box.item.event.title, open),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier.size(laneWidth.dp, box.height.dp).clip(shape)
                .background(PersonalEventStyle.fill(box.item.event.color))
                .border(1.dp, PersonalEventStyle.color(box.item.event.color), shape)
                .padding(horizontal = 2.dp),
            verticalArrangement = Arrangement.spacedBy(PersonalEventBoxText.spacing.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (text.showsName) {
                Text(
                    box.item.event.title,
                    maxLines = maxOf(1, nameLines),
                    overflow = TextOverflow.Ellipsis,
                    style = PersonalEventBoxText.nameStyle(base, scale, density),
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            for (line in text.time) {
                // Lighter than the name, but darker than a lesson's gray, to be read on the calendar's color.
                Text(
                    line,
                    maxLines = 1,
                    softWrap = false,
                    style = PersonalEventBoxText.style(base, text.timeSize, density),
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f),
                )
            }
        }
    }
}

/** Only the name takes touches; the lesson inside the frame keeps its own. */
@Composable
private fun FrameBox(
    day: LocalDate,
    box: PersonalEventGrid.Box,
    style: PersonalEventGrid.Style.Frame,
    titles: List<String>,
    width: Double,
    scale: Double,
    open: () -> Unit,
) {
    val index = style.index
    val line = if (style.count > 2) 1.5 else 2.0
    val step = if (style.count > 2) 1.5 else 2.5
    // The names lie half a dp under the innermost line, so that no gap shows between them.
    val inner = (style.count - 1) * step + line - 0.5
    // The last strip that fits inside the frame also names the events that have none.
    val strips = maxOf(1, ((box.height - inner * 2 + scale) / (15 * scale)).toInt())
    if (index < strips) {
        val title = if (index == strips - 1 && style.count > strips) titles.drop(index).joinToString("、") else box.item.event.title
        val height = 14 * scale
        val top = inner + index * 15 * scale
        // Around the same centers as the frame's own corners; straight below, except close to the frame's lower end.
        val corner = maxOf(0.0, cardRadius - inner)
        val upper = maxOf(0.0, corner - (top - inner)).dp
        val lower = maxOf(0.0, corner - (box.height - inner - top - height)).dp
        Box(
            Modifier.offset(inner.dp, (box.y + top).dp)
                .size((width - inner * 2).coerceAtLeast(0.0).dp, height.dp)
                .clip(RoundedCornerShape(upper, upper, lower, lower))
                .background(PersonalEventStyle.fill(box.item.event.color))
                .eventButton(day, box.item, title, open),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                title,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = PersonalEventBoxText.nameStyle(MaterialTheme.typography.bodySmall, scale, LocalDensity.current),
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
    FrameLine(box, inset = index * step, line, width)
}

private fun Modifier.eventButton(day: LocalDate, item: PersonalEventDay.Item, title: String, open: () -> Unit): Modifier =
    testTag("personal-event-box-${day.iso8601}")
        .clickable(role = Role.Button, onClick = open)
        .semantics {
            contentDescription = title
            stateDescription = personalEventTime(item)
        }
