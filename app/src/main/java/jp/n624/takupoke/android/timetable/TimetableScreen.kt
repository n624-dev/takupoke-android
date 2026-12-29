package jp.n624.takupoke.android.timetable

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import java.time.LocalDate
import jp.n624.takupoke.android.changes.sectionHeader
import jp.n624.takupoke.android.shell.ButtonRow
import jp.n624.takupoke.android.shell.InlineWarning
import jp.n624.takupoke.android.shell.LabeledContent
import jp.n624.takupoke.android.shell.ListRow
import jp.n624.takupoke.android.shell.LoadingRow
import jp.n624.takupoke.android.shell.LocalMainColor
import jp.n624.takupoke.android.shell.NavigationRow
import jp.n624.takupoke.android.shell.ScreenScaffold
import jp.n624.takupoke.android.shell.TimetableAdaptiveContainer
import jp.n624.takupoke.android.shell.displayColor
import jp.n624.takupoke.android.shell.horizontalSizeClass
import jp.n624.takupoke.core.common.AdaptiveLayout
import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.common.TimetablePaneArrangement
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.notifications.ScheduleUpdateNotice
import jp.n624.takupoke.core.personal.PersonalEventsState
import jp.n624.takupoke.core.special.TimetableDisplayText
import jp.n624.takupoke.core.timetable.ArtElective
import jp.n624.takupoke.core.timetable.ChangeRange
import jp.n624.takupoke.core.timetable.lessonSelection
import jp.n624.takupoke.core.timetable.SpecialSelection
import jp.n624.takupoke.core.timetable.TimetableSchedule
import jp.n624.takupoke.core.timetable.TimetableSchedule.GridBlock
import kotlinx.coroutines.delay

/** Everything the timetable tab opens or starts outside itself. */
interface TimetableDestinations {
    /** Reads the saved materials again after a failure. */
    fun retryMaterials()
    fun open(action: TimetableWeekNotice.Action)
    fun chooseClasses()
    fun chooseChangeClasses()
    fun showPersonalEvents(shown: Boolean)

    @Composable
    fun PersonalEvents(day: LocalDate, close: () -> Unit)
}

/** The values of [TimetableSettings] at one moment. */
private class TimetableChoices(
    val savedClasses: List<String>,
    val savedChangeClasses: List<String>,
    val art: ArtElective?,
    val international: Boolean,
    val includesChanges: Boolean,
    val range: ChangeRange,
    val schoolYear: String,
) {
    val classes = savedClasses.filter { it in TimetableSchedule.selectableClasses }
    val ownChangeClasses = savedChangeClasses.isNotEmpty()
    val changeClasses = if (ownChangeClasses) savedChangeClasses.filter { it in TimetableSchedule.selectableClasses } else classes
}

@Composable
private fun TimetableSettings.collect(): TimetableChoices {
    val classes by this.selectedClasses.flow.collectAsState()
    val changeClasses by this.changeClasses.flow.collectAsState()
    val art by this.art.flow.collectAsState()
    val international by this.international.flow.collectAsState()
    val includesChanges by this.includesChanges.flow.collectAsState()
    val range by this.changeRange.flow.collectAsState()
    val schoolYear by this.changeSchoolYear.flow.collectAsState()
    return remember(classes, changeClasses, art, international, includesChanges, range, schoolYear) {
        TimetableChoices(
            decodeClasses(classes), decodeClasses(changeClasses), ArtElective.fromRawValue(art), international, includesChanges,
            ChangeRange.fromRawValue(range) ?: ChangeRange.today, schoolYear,
        )
    }
}

/** The timetable tab, drawn from a snapshot of the saved data. */
@Composable
fun TimetableScreen(
    sources: TimetableSources,
    settings: TimetableSettings,
    personal: PersonalEventsState,
    destinations: TimetableDestinations,
    currentDay: () -> LocalDate,
    state: TimetableScreenState = TimetableScreenState.remembered(currentDay),
    todayRequested: Boolean = false,
    onTodayRequestConsumed: () -> Unit = {},
    updateRequest: ScheduleUpdateNotice? = null,
    onUpdateRequestConsumed: () -> Unit = {},
) {
    val choices = settings.collect()
    val content = remember(sources.scheduleRevision, choices, state.today) {
        sources.content(choices.classes, choices.international, choices.includesChanges, state.today, choices.art)
    }
    val bounds = remember(content, state.anchor) { content.reachableWeeks(state.anchor) }

    RefreshToday(state, currentDay)
    LaunchedEffect(todayRequested) {
        if (!todayRequested) return@LaunchedEffect
        state.showToday(currentDay())
        onTodayRequestConsumed()
    }
    val updateReady = sources.readyForCurrentPeriod && sources.materialsLoad.finished &&
        (updateRequest?.kind == ScheduleUpdateNotice.Kind.changes || sources.specials.ready || sources.specials.failed)
    LaunchedEffect(updateRequest, updateReady) {
        if (updateRequest == null || !updateReady) return@LaunchedEffect
        state.showUpdate(updateRequest, currentDay(), sources, content, choices.schoolYear)
        onUpdateRequestConsumed()
    }
    // Before the data is read the reachable weeks are not known.
    LaunchedEffect(bounds, sources.materialsLoad.ready) {
        if (sources.materialsLoad.ready) state.week = state.week.coerceIn(bounds)
    }
    // Details hold copies of lessons, so they close when the data or the choices behind them change.
    LaunchedEffect(content) { state.closeDetails() }

    val available = remember(sources.scheduleRevision) { TimetableSchedule.classes(sources.materials, sources.specialAnalyses).toSet() }
    val screen = TimetableScreenContent(sources, settings, choices, personal, destinations, state, content, bounds, available)
    var paneShown by remember { mutableStateOf(false) }
    TimetableAdaptiveContainer(
        usesPane = AdaptiveLayout.usesTimetablePane(horizontalSizeClass()),
        onPaneShown = { paneShown = it },
        main = { screen.Main(it) },
        pane = { screen.Pane(it) },
    )
    screen.Overlays(paneShown)
}

/** The day can change while the tab stays open. */
@Composable
private fun RefreshToday(state: TimetableScreenState, currentDay: () -> LocalDate) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, state) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                state.refreshToday(currentDay())
                delay(15_000)
            }
        }
    }
}

private class TimetableScreenContent(
    val sources: TimetableSources,
    val settings: TimetableSettings,
    val choices: TimetableChoices,
    val personal: PersonalEventsState,
    val destinations: TimetableDestinations,
    val state: TimetableScreenState,
    val content: TimetableContent,
    val bounds: ClosedRange<LocalDate>,
    /** The classes that the saved materials contain. */
    val available: Set<String>,
) : TimetableGridActions {
    @Composable
    fun Main(arrangement: TimetablePaneArrangement) = ScreenScaffold(tr("時間割")) { padding ->
        val changes = if (arrangement.showsPane) null else changeList()
        val notices = notices()
        LazyColumn(
            Modifier.padding(padding).fillMaxSize().testTag("timetable-list"),
            contentPadding = PaddingValues(bottom = 24.dp),
        ) {
            val load = sources.materialsLoad
            if (!load.ready) {
                item("loading") { Loading(load) }
                return@LazyColumn
            }
            if (!arrangement.controlsInPane) classSection()
            sectionHeader(tr("週の時間割"))
            if (!arrangement.controlsInPane) item("week-controls") { Controls() }
            item("week-notices") { WeekHead(notices) }
            item("week") { Week() }
            if (changes != null) changesSection(changes, changeControls(changes))
        }
    }

    /** The changes beside the week, or the opened detail instead of them. */
    @Composable
    fun Pane(arrangement: TimetablePaneArrangement) {
        // Below a fold the pane does not touch the status bar.
        val insets = if (arrangement.controlsInPane) Modifier.consumeWindowInsets(WindowInsets.statusBars) else Modifier
        Box(insets.fillMaxSize().testTag("timetable-side-pane")) {
            val detail = state.detail
            if (detail != null) {
                TimetableDetailView(detail, content, state::closeDetails)
                return@Box
            }
            ScreenScaffold(tr("時間割変更一覧")) { padding ->
                val changes = changeList()
                LazyColumn(Modifier.padding(padding).fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
                    if (!sources.materialsLoad.ready) return@LazyColumn
                    if (arrangement.controlsInPane) {
                        classSection()
                        sectionHeader(tr("週の時間割"))
                        item("week-controls") { Controls() }
                    }
                    changesSection(changes, changeControls(changes))
                }
            }
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    fun Overlays(paneShown: Boolean) {
        val detail = state.detail
        if (detail != null && !paneShown) TimetableDetailSheet(detail, content, state::closeDetails)
        state.personalDay?.let { day ->
            ModalBottomSheet(state::closeDetails, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), dragHandle = null) {
                destinations.PersonalEvents(day, state::closeDetails)
            }
        }
        if (state.pickingWeek) {
            WeekPicker(state.week, bounds, onDismiss = { state.pickingWeek = false }) {
                state.week = it
                state.pickingWeek = false
            }
        }
    }

    @Composable
    private fun Loading(load: SourceLoad) = Column(Modifier.fillMaxWidth()) {
        if (load.failed && !load.busy) {
            ListRow { InlineWarning(load.message ?: tr("データを読み込めませんでした。")) }
            ButtonRow(tr("再試行"), Modifier.testTag("timetable-retry"), onClick = destinations::retryMaterials)
        } else {
            LoadingRow(tr("読み込み中⋯"))
        }
    }

    private fun LazyListScope.classSection() {
        sectionHeader(tr("表示クラス"))
        item("classes") {
            Column(Modifier.fillMaxWidth()) {
                val saved = choices.savedClasses
                val value = if (saved.isEmpty()) tr("未選択") else TimetableDisplayText.classNames(saved)
                NavigationRow(tr("クラス"), Modifier.testTag("timetable-class-selection"), value = value, onClick = destinations::chooseClasses)
                if (saved.any { it !in available }) {
                    ListRow { InlineWarning(tr("保存したクラスの一部は現在の資料にありません。選択は保持しています。")) }
                }
            }
        }
    }

    @Composable
    private fun notices(): List<TimetableWeekNotice> = remember(sources, content, state.week, choices.schoolYear) {
        weekNotices(sources, content, state.week, choices.schoolYear)
    }

    @Composable
    private fun changeList(): TimetableChangeList {
        // Only the list of the week depends on the shown week.
        val week = if (choices.range == ChangeRange.week) state.week else state.today
        return remember(content, choices, week) { TimetableChangeList(content, choices.changeClasses, choices.range, week) }
    }

    @Composable
    private fun Controls() = Column(Modifier.fillMaxWidth()) {
        WeekControls(
            state.week, bounds,
            onMove = { days -> state.week.plusDays(days.toLong()).takeIf { it in bounds }?.let { state.week = it } },
            onCalendar = { state.pickingWeek = true },
        )
        LayerToggles(
            choices.includesChanges, { settings.includesChanges.value = it },
            personal.showsInTimetable.takeIf { personal.enabled }, destinations::showPersonalEvents,
        )
    }

    @Composable
    private fun WeekHead(notices: List<TimetableWeekNotice>) = Column(Modifier.fillMaxWidth()) {
        state.focus?.let {
            LabeledContent(tr("通知から表示した日"), JapaneseDateDisplay.monthDay(it), Modifier.testTag("timetable-update-day"))
        }
        state.message?.let {
            ListRow(Modifier.testTag("timetable-update-message")) {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        val hasWarnings = notices.any { it.summary != null }
        WeekNotices(
            notices,
            expanded = hasWarnings && state.noticesExpanded,
            onExpanded = { state.noticesExpanded = it },
            onAction = destinations::open,
        )
        if (choices.classes.isEmpty()) {
            if (choices.savedClasses.isEmpty()) QuietRow(tr("クラスを設定すると時間割を表示します。"))
            else ListRow { InlineWarning(tr("保存したクラスは現在の資料に見つかりません。資料を再解析するか、クラスを選び直してください。")) }
        }
    }

    @Composable
    private fun Week() {
        if (choices.classes.isEmpty()) {
            WeekEvents(content, state.week, Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
            return
        }
        val events = remember(personal) {
            TimetablePersonalEvents(
                personal.enabled, personal.showsInTimetable, personal.exactStyle, if (personal.active) personal.days else emptyMap(),
            )
        }
        val texts = rememberTimetableTextMeasurements()
        val accent = LocalMainColor.current.displayColor()
        BoxWithConstraints(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
            val width = maxWidth.value
            val builder = remember(content, texts, width, events) { WeekGridBuilder(content, texts, width, events) }
            // Prepared weeks stay ready when the user returns to them.
            val grids = remember(builder) { HashMap<LocalDate, WeekGrid>() }
            TimetableWeekPager(state.week, bounds, { state.week = it }, accent) { week, displayed, resetScroll ->
                TimetableWeekPage(
                    grids.getOrPut(week) { builder.build(week) }, builder, displayed, resetScroll, accent,
                    personalEventsShown = events.showsInTimetable,
                    actions = this@TimetableScreenContent,
                    focusDay = state.focus.takeIf { displayed },
                )
            }
        }
    }

    private fun changeControls(list: TimetableChangeList) = ChangeListControls(
        savedClasses = if (choices.ownChangeClasses) choices.savedChangeClasses else choices.savedClasses,
        ownClasses = choices.ownChangeClasses,
        someUnavailable = choices.savedChangeClasses.any { it !in available },
        hidesPending = choices.includesChanges && list.range == ChangeRange.week && list.classes.toSet() == choices.classes.toSet(),
        onRange = { settings.changeRange.value = it.rawValue },
        onChooseClasses = destinations::chooseChangeClasses,
        onResetClasses = { settings.changeClasses.value = "" },
        onOpenMaterial = { destinations.open(TimetableWeekNotice.Action.Changes) },
        onOpen = { state.open(TimetableDetail.Change(it)) },
    )

    override fun openCard(card: TimetableSchedule.DayCard, day: LocalDate) {
        val block = card.block
        state.open(
            when (val shown = block.content) {
                is GridBlock.Content.Normal ->
                    TimetableDetail.Lesson(card.lessonSelection(day))
                is GridBlock.Content.Special -> TimetableDetail.Special(
                    SpecialSelection(
                        shown.item, block.startPeriod, block.endPeriod, content.cardTime(card, day), block.continuation, card.classNames,
                    ),
                )
                is GridBlock.Content.Change -> {
                    val others = card.blocks.drop(1).mapNotNull { (it.content as? GridBlock.Content.Change)?.change }
                    TimetableDetail.Change(
                        content.changeSelection(shown.change).copy(additionalAffiliations = others.map { content.changeSelection(it) }),
                    )
                }
            },
        )
    }

    override fun openPersonalEvents(day: LocalDate) = state.openPersonalEvents(day)
}
