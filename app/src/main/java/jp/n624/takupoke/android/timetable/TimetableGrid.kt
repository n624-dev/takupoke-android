package jp.n624.takupoke.android.timetable

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import java.time.LocalDate
import jp.n624.takupoke.android.personal.PersonalEventBoxes
import jp.n624.takupoke.android.personal.PersonalEventHeader
import jp.n624.takupoke.core.changes.changeKind
import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.common.iso8601
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.special.TimetableDisplayText
import jp.n624.takupoke.core.special.TimetableLessonNames
import jp.n624.takupoke.core.timetable.TimetableSchedule
import jp.n624.takupoke.core.timetable.TimetableSchedule.GridBlock
import kotlin.math.roundToInt

private val cardShape = RoundedCornerShape(10.dp)

/** The color of changes, warnings and events, readable on both themes. */
@Composable
internal fun changeColor(): Color = if (isSystemInDarkTheme()) Color(0xFFFFB74D) else Color(0xFFB45300)

/** What the user can open from a week. */
interface TimetableGridActions {
    fun openCard(card: TimetableSchedule.DayCard, day: LocalDate)
    fun openPersonalEvents(day: LocalDate)
}

/** One week: dates, periods and cards in a table, and the week's events below it. */
@Composable
internal fun TimetableWeekPage(
    grid: WeekGrid,
    builder: WeekGridBuilder,
    displayed: Boolean,
    resetScroll: Boolean,
    accent: Color,
    personalEventsShown: Boolean,
    actions: TimetableGridActions,
    focusDay: LocalDate? = null,
) {
    val content = builder.content
    val scroll = rememberScrollState()
    // Keep the departing columns in place until the slide finishes.
    LaunchedEffect(resetScroll) { if (resetScroll) scroll.scrollTo(0) }
    ScrollToDay(grid, builder, scroll, focusDay)
    Column(Modifier.fillMaxWidth()) {
        val label = tr("%@の週の時間割", TimetableDisplayText.classNames(content.classes))
        val semantics = if (displayed) Modifier.testTag("timetable-week-grid").semantics { contentDescription = label } else Modifier
        // The scroll belongs to the shown week only, so that a touch during a slide cannot move the leaving one.
        Box(semantics.fillMaxWidth().horizontalScroll(scroll, enabled = displayed)) {
            WeekColumns(widths = listOf(grid.periodColumnWidth) + grid.columns.map { it.width }) {
                PeriodHeading(grid)
                grid.columns.forEach { DayHeader(it, content, accent, personalEventsShown, actions) }
                PeriodColumn(grid, builder)
                grid.columns.forEachIndexed { index, column -> DayColumn(grid, column, index, builder, actions) }
            }
        }
        WeekEvents(content, grid.week, Modifier.padding(horizontal = 20.dp, vertical = 8.dp), divided = true)
    }
}

/** A notification opens the week at its day. */
@Composable
private fun ScrollToDay(grid: WeekGrid, builder: WeekGridBuilder, scroll: ScrollState, day: LocalDate?) {
    val density = androidx.compose.ui.platform.LocalDensity.current
    LaunchedEffect(day, scroll.maxValue) {
        val index = grid.columns.indexOfFirst { it.day == day }
        if (index < 0 || scroll.maxValue == 0 || scroll.maxValue == Int.MAX_VALUE) return@LaunchedEffect
        val start = grid.periodColumnWidth + WeekGridBuilder.SPACING +
            grid.columns.take(index).sumOf { (it.width + WeekGridBuilder.SPACING).toDouble() }.toFloat()
        scroll.scrollTo(with(density) { start.dp.roundToPx() })
    }
}

/** Two rows of columns. The dates of a week share the height of the tallest one, with its events and warnings. */
@Composable
private fun WeekColumns(widths: List<Float>, content: @Composable () -> Unit) {
    Layout(content) { measurables, _ ->
        val spacing = WeekGridBuilder.SPACING.dp.roundToPx()
        val columns = widths.map { it.dp.roundToPx() }
        val headers = measurables.take(widths.size)
        val header = headers.zip(columns).maxOf { (cell, width) -> cell.maxIntrinsicHeight(width) }
        val placeables = measurables.mapIndexed { index, cell ->
            val width = columns[index % widths.size]
            cell.measure(if (index < widths.size) Constraints.fixed(width, header) else Constraints.fixedWidth(width))
        }
        val body = placeables.drop(widths.size).maxOf { it.height }
        // The last day keeps the same gap to the edge as to its neighbour.
        layout(columns.sum() + columns.size * spacing, header + spacing + body) {
            var x = 0
            columns.forEachIndexed { index, width ->
                placeables[index].place(x, 0)
                placeables[index + widths.size].place(x, header + spacing)
                x += width + spacing
            }
        }
    }
}

@Composable
private fun PeriodHeading(grid: WeekGrid) {
    Box(contentAlignment = Alignment.Center) {
        if (!grid.eventsOnly) {
            Text(tr("時限"), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
        }
    }
}

@Composable
private fun PeriodColumn(grid: WeekGrid, builder: WeekGridBuilder) {
    if (grid.eventsOnly) {
        val height = if (grid.rows.boxes.isEmpty()) grid.rowHeight else grid.rows.total
        Spacer(Modifier.height(height.dp))
        return
    }
    val texts = builder.texts
    Box(Modifier.height(grid.rows.total.dp)) {
        grid.rows.heights.forEachIndexed { index, height ->
            val period = index + 1
            val time = remember(grid) { builder.content.commonPeriodTime(period, grid.days) }
            val spoken = listOfNotNull(TimetableDisplayText.periodLabel(period), time?.let(TimetableDisplayText::clockRange)).joinToString("、")
            Column(
                Modifier
                    .offset(y = grid.rows.origins[index].dp)
                    .fillMaxWidth()
                    .height(height.dp)
                    .testTag("timetable-period-$period")
                    .clearAndSetSemantics { contentDescription = spoken },
                verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(period.toString(), style = texts.style(builder.periodNumberFont), maxLines = 1)
                if (time != null) {
                    Text(
                        TimetableDisplayText.periodTime(time),
                        style = texts.style(builder.detailFont),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun DayHeader(
    column: DayGridColumn,
    content: TimetableContent,
    accent: Color,
    personalEventsShown: Boolean,
    actions: TimetableGridActions,
) {
    val day = column.day
    val isToday = day == content.today
    val background = if (isToday) accent.copy(alpha = 0.16f) else MaterialTheme.colorScheme.surfaceContainerHigh
    val events = content.schedule.sourceIndex.plan(day).headerEvents(column.fullDayEventTitle != null)
    val date = "${JapaneseDateDisplay.monthDay(day)}" to JapaneseDateDisplay.fullWeekday(day)
    val spoken = if (isToday) tr("%@、%@、今日", date.first, date.second) else tr("%@、%@", date.first, date.second)
    Column(Modifier.background(background, cardShape), horizontalAlignment = Alignment.CenterHorizontally) {
        Column(
            Modifier
                .testTag("timetable-day-${day.iso8601}")
                .semantics(mergeDescendants = true) { }
                .fillMaxWidth()
                .padding(3.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                Modifier.clearAndSetSemantics { contentDescription = spoken },
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                val weekday = JapaneseDateDisplay.weekday(day)
                val english = JapaneseDateDisplay.isEnglish(JapaneseDateDisplay.locale)
                HeaderText(JapaneseDateDisplay.numeric(day), MaterialTheme.typography.bodyMedium, FontWeight.Bold)
                HeaderText(if (english) weekday else "($weekday)", MaterialTheme.typography.bodySmall)
                if (isToday) HeaderText(tr("今日"), MaterialTheme.typography.labelSmall, FontWeight.Bold)
            }
            if (column.hasWarning) {
                Icon(
                    Icons.Filled.Warning,
                    contentDescription = tr("要確認。詳細は週の時間割の上部にあります"),
                    Modifier.size(14.dp),
                    tint = changeColor(),
                )
            }
            events.forEach { HeaderText(TimetableDisplayText.kana(it.title), MaterialTheme.typography.labelSmall) }
        }
        if (column.personalItems.isNotEmpty()) {
            PersonalEventHeader(day, column.personalItems, showsBoxes = personalEventsShown) { actions.openPersonalEvents(day) }
        }
    }
}

@Composable
private fun HeaderText(text: String, style: androidx.compose.ui.text.TextStyle, weight: FontWeight? = null) {
    Text(text, style = style, fontWeight = weight, textAlign = TextAlign.Center)
}

@Composable
private fun DayColumn(grid: WeekGrid, column: DayGridColumn, index: Int, builder: WeekGridBuilder, actions: TimetableGridActions) {
    val rows = grid.rows
    val boxes = rows.boxes.getOrNull(index).orEmpty()
    val title = column.fullDayEventTitle
    if (grid.eventsOnly && rows.boxes.isEmpty() && title != null) {
        FullDayEventCard(title, builder, Modifier.heightIn(min = grid.rowHeight.dp))
        return
    }
    Box(Modifier.height(rows.total.dp)) {
        if (title != null) {
            val height = rows.lessonsBottom - rows.lessonsTop
            FullDayEventCard(title, builder, Modifier.offset(y = rows.lessonsTop.dp).height(height.dp))
        } else {
            DayCards(grid, column, builder, actions)
        }
        if (boxes.isNotEmpty()) {
            PersonalEventBoxes(column.day, boxes, column.width.dp, builder.scale.toDouble()) { actions.openPersonalEvents(column.day) }
        }
    }
}

@Composable
private fun FullDayEventCard(title: String, builder: WeekGridBuilder, modifier: Modifier) {
    val color = changeColor()
    Box(
        modifier
            .fillMaxWidth()
            .background(color.copy(alpha = 0.12f), cardShape)
            .border(1.dp, color.copy(alpha = 0.3f), cardShape)
            .testTag("timetable-event-$title")
            .clearAndSetSemantics { contentDescription = title }
            .padding(3.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(TimetableDisplayText.kana(title), style = builder.texts.style(builder.eventFont))
    }
}

@Composable
private fun DayCards(grid: WeekGrid, column: DayGridColumn, builder: WeekGridBuilder, actions: TimetableGridActions) {
    val rows = grid.rows
    val noClass = builder.content.schedule.sourceIndex.plan(column.day).isNoClass
    column.layout.emptyPeriods(rows.heights.size).forEach { period ->
        EmptyPeriod(
            column.day, period, unconfirmed = period in column.unconfirmedPeriods, noClass,
            Modifier.offset(y = rows.origins[period - 1].dp).fillMaxWidth().height(rows.heights[period - 1].dp),
        )
    }
    column.layout.placements.forEachIndexed { index, placement ->
        val block = placement.card.block
        val top = rows.origins[block.startPeriod - 1]
        val width = builder.laneWidth(placement.laneSpan)
        GridCard(
            placement.card, column.day, grid.days, builder, width, column.personalOverlaps.getOrNull(index).orEmpty(),
            Modifier
                .offset(x = builder.laneOffset(placement.startLane).dp, y = top.dp)
                .size(width.dp, (rows.bottom(block.endPeriod) - top).dp),
        ) { actions.openCard(placement.card, column.day) }
    }
}

@Composable
private fun EmptyPeriod(day: LocalDate, period: Int, unconfirmed: Boolean, noClass: Boolean, modifier: Modifier) {
    val label = tr("%@、%@、資料の確認が必要です", JapaneseDateDisplay.monthDay(day), TimetableDisplayText.periodLabel(period))
    val background = if (noClass) changeColor().copy(alpha = 0.10f) else MaterialTheme.colorScheme.surfaceContainerLow
    Box(
        modifier
            .background(background, cardShape)
            .border(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f), cardShape)
            .testTag("timetable-empty-${day.iso8601}-$period")
            .clearAndSetSemantics { if (unconfirmed) contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        when {
            unconfirmed -> Text("?", color = MaterialTheme.colorScheme.onSurfaceVariant, fontWeight = FontWeight.Bold)
            !noClass -> Text("—", color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f))
        }
    }
}

@Composable
private fun GridCard(
    card: TimetableSchedule.DayCard,
    day: LocalDate,
    days: List<LocalDate>,
    builder: WeekGridBuilder,
    width: Float,
    overlap: String,
    modifier: Modifier,
    open: () -> Unit,
) {
    val lines = remember(card, day, builder, width) { builder.cardLines(card, day, days, width) }
    val label = remember(card, day, builder) { cardLabel(card, day, builder.content) }
    val texts = builder.texts
    val color = if (card.block.content is GridBlock.Content.Change) changeColor() else MaterialTheme.colorScheme.onSurface
    val hint = tr("授業詳細を開きます")
    Column(
        modifier
            .clip(cardShape)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .border(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f), cardShape)
            .clickable(onClickLabel = hint, role = Role.Button, onClick = open)
            .testTag("timetable-card-${day.iso8601}-${card.block.startPeriod}")
            .semantics {
                contentDescription = label
                if (overlap.isNotEmpty()) stateDescription = overlap
            }
            .padding(3.dp),
        verticalArrangement = Arrangement.spacedBy(1.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        lines.forEach { line ->
            // The label above already says everything on the card.
            val quiet = Modifier.clearAndSetSemantics { }
            val text = @Composable {
                Text(
                    line.text,
                    quiet,
                    style = texts.style(line.font),
                    color = if (line.role == CardLine.Role.time) MaterialTheme.colorScheme.onSurfaceVariant else color,
                    maxLines = line.maxLines ?: Int.MAX_VALUE,
                )
            }
            when (line.role) {
                CardLine.Role.badge -> Row(verticalAlignment = Alignment.CenterVertically) {
                    ChangeIcon(builder.scale, color)
                    text()
                }
                CardLine.Role.stackedBadge -> {
                    ChangeIcon(builder.scale, color)
                    text()
                }
                else -> text()
            }
        }
    }
}

@Composable
private fun ChangeIcon(scale: Float, color: Color) {
    Icon(Icons.Filled.Refresh, contentDescription = null, Modifier.size((9.6f * scale).dp), tint = color)
}

/** TalkBack hears the full names, not the shortened ones on the card. */
internal fun cardLabel(card: TimetableSchedule.DayCard, day: LocalDate, content: TimetableContent): String {
    val block = card.block
    var kind: String? = null
    val names = when (val shown = block.content) {
        is GridBlock.Content.Normal -> content.lessonNames(shown.lesson)
        is GridBlock.Content.Special -> shown.item.lesson.let { TimetableLessonNames(it.subject, it.teacher, it.room) }
        is GridBlock.Content.Change -> {
            val named = TimetableDisplayText.changeKind(shown.change).ifEmpty { tr("授業・行事") }
            kind = if (shown.change.retainedFrom == null) named else tr("前回結果の%@", named)
            content.changeNames(shown.change).after
        }
    }
    val periods = if (block.startPeriod == block.endPeriod) TimetableDisplayText.periodLabel(block.startPeriod)
    else tr("%lld限から%lld限", block.startPeriod, block.endPeriod)
    val lesson = TimetableDisplayText.lessonAccessibilityLabel(names, content.cardTime(card, day), kind)
    return tr("%@、%@、%@、%@", JapaneseDateDisplay.monthDay(day), TimetableDisplayText.classNames(card.classNames), periods, lesson)
}

/** The school events of the week by date. */
@Composable
internal fun WeekEvents(content: TimetableContent, week: LocalDate, modifier: Modifier = Modifier, divided: Boolean = false) {
    val rows = remember(content, week) {
        (0L..6L).map(week::plusDays).mapNotNull { day ->
            val titles = TimetableSchedule.events(day, content.schedule.events).map { it.title }
            if (titles.isEmpty()) null
            else JapaneseDateDisplay.numeric(day) + " " + TimetableDisplayText.kana(titles.joinToString("・"))
        }
    }
    if (rows.isEmpty()) return
    Column(modifier.fillMaxWidth().testTag("timetable-week-events"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (divided) HorizontalDivider(Modifier.padding(bottom = 8.dp))
        rows.forEach {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
