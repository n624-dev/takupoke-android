package jp.n624.takupoke.android.study

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.ParagraphStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import jp.n624.takupoke.android.R
import jp.n624.takupoke.android.links.LinksView
import jp.n624.takupoke.android.links.SearchField
import jp.n624.takupoke.android.links.linkRows
import jp.n624.takupoke.android.links.listHeader
import jp.n624.takupoke.android.links.listNote
import jp.n624.takupoke.android.shell.LoadingRow
import jp.n624.takupoke.android.shell.LocalApplicationData
import jp.n624.takupoke.android.shell.LocalNavigator
import jp.n624.takupoke.android.shell.ScreenScaffold
import jp.n624.takupoke.android.shell.VerticalFoldReader
import jp.n624.takupoke.android.shell.horizontalSizeClass
import jp.n624.takupoke.android.timetable.TimetablePrimaryClassSelection
import jp.n624.takupoke.android.timetable.decodeClasses
import jp.n624.takupoke.core.common.AdaptiveLayout
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.links.LinkSearch
import jp.n624.takupoke.core.links.SavedLinks
import jp.n624.takupoke.core.special.TimetableDisplayText
import jp.n624.takupoke.core.syllabus.SyllabusEntry
import jp.n624.takupoke.core.syllabus.SyllabusLibrary
import jp.n624.takupoke.core.syllabus.SyllabusScope
import jp.n624.takupoke.core.timetable.TimetableSchedule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The results belong to exactly this query, list of links, set of hidden links and syllabus. */
private data class StudyRequest(
    val query: String, val list: SavedLinks?, val hidden: Set<String>, val library: SyllabusLibrary?,
)

private class StudyResult(val request: StudyRequest, val subjects: List<SyllabusEntry>, val links: List<LinkSearch.Hit>)

/**
 * The Study tab: the syllabus, the links, and one search over both. Without syllabus data it is the
 * links alone, and nothing says so.
 */
@Composable
fun StudyView() {
    val data = LocalApplicationData.current
    val links = data.links
    val list by links.state.collectAsStateWithLifecycle()
    val preferences by links.preferences.collectAsStateWithLifecycle()
    val scope by data.syllabusScope.collectAsStateWithLifecycle()
    val hasData by data.syllabusDepartment.hasData.collectAsStateWithLifecycle()
    val library = syllabusLibrary(scope)
    val entry = when {
        scope.needs != null -> StudyEntry.classes.takeIf { hasData || library != null }
        else -> StudyEntry.syllabus.takeIf { library != null }
    }

    var query by rememberSaveable { mutableStateOf("") }
    val request = remember(query, list.current, preferences.preferences.hiddenIDs, library) {
        StudyRequest(LinkSearch.normalize(query), list.current, preferences.preferences.hiddenIDs, library)
    }
    var completed by remember { mutableStateOf<StudyResult?>(null) }
    LaunchedEffect(request) {
        if (request.query.isEmpty()) {
            completed = null
            return@LaunchedEffect
        }
        val subjects = request.library?.let { withContext(Dispatchers.Default) { it.search(query) } }.orEmpty()
        val hits = if (request.list == null) emptyList() else links.search(request.query, request.hidden) ?: return@LaunchedEffect
        completed = StudyResult(request, subjects, hits)
    }
    LaunchedEffect(data) {
        launch { links.refresh() }
        launch { data.syllabusDepartment.refresh() }
    }

    ScreenScaffold(tr("学習")) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            SearchField(
                query, if (entry == null) tr("リンクを検索") else tr("科目・リンクを検索"), Modifier.testTag("study-search"),
            ) { query = it }
            if (request.query.isEmpty()) {
                StudyEntries(entry, scope)
                return@Column
            }
            VerticalFoldReader(Modifier.weight(1f)) { fold ->
                BoxWithConstraints {
                    val columns = AdaptiveLayout.linkColumns(horizontalSizeClass(), maxWidth.value.toDouble(), fold != null)
                    LazyColumn(Modifier.fillMaxSize()) {
                        val result = completed?.takeIf { it.request == request }
                        val loadingLinks = list.current == null && (list.busy || !list.ready && !list.failed)
                        if (result == null || loadingLinks && result.subjects.isEmpty()) {
                            item { LoadingRow(tr("検索中⋯")) }
                            return@LazyColumn
                        }
                        if (result.subjects.isNotEmpty()) {
                            listHeader(tr("科目"))
                            items(result.subjects, key = { "subject:${it.id}" }, contentType = { "subject" }) {
                                SyllabusSubjectRow(it, ofAllGrades = true)
                            }
                        }
                        if (result.links.isNotEmpty()) {
                            listHeader(tr("リンク"))
                            linkRows(result.links.map { it.item to it.category }, columns, links)
                        }
                        if (result.subjects.isEmpty() && result.links.isEmpty()) listNote(tr("見つかりませんでした。"))
                    }
                }
            }
        }
    }
}

/** What stands beside the links; nothing without syllabus data. */
@Suppress("EnumEntryName")
private enum class StudyEntry { syllabus, classes }

/** Two large buttons of the same height, or one below the other with a large text size. */
@Composable
private fun StudyEntries(entry: StudyEntry?, scope: SyllabusScope) {
    val space = Arrangement.spacedBy(12.dp)
    val area = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp)
    when {
        entry == null -> Column(area) { LinksButton(Modifier.fillMaxWidth()) }
        LocalDensity.current.fontScale >= 1.5f -> Column(area, verticalArrangement = space) {
            SyllabusButton(entry, scope, Modifier.fillMaxWidth())
            LinksButton(Modifier.fillMaxWidth())
        }
        else -> Row(area.height(IntrinsicSize.Min), horizontalArrangement = space) {
            SyllabusButton(entry, scope, Modifier.weight(1f).fillMaxHeight())
            LinksButton(Modifier.weight(1f).fillMaxHeight())
        }
    }
}

@Composable
private fun LinksButton(modifier: Modifier) {
    val navigator = LocalNavigator.current
    StudyButton(R.drawable.ic_links_link, "study-links", modifier, { navigator.push("study/links") { LinksView(LocalApplicationData.current.links) } }) {
        ButtonName(tr("リンク"))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SyllabusButton(entry: StudyEntry, scope: SyllabusScope, modifier: Modifier) {
    val navigator = LocalNavigator.current
    if (entry == StudyEntry.syllabus) {
        StudyButton(R.drawable.ic_study_book, "study-syllabus", modifier, { navigator.push("study/syllabus") { SyllabusView() } }) {
            ButtonName(tr("シラバス"))
        }
        return
    }
    val selected by LocalApplicationData.current.preferences.timetableSelectedClasses.flow.collectAsStateWithLifecycle()
    val classes = decodeClasses(selected)
    StudyButton(R.drawable.ic_study_people, "study-class", modifier, { navigator.push("study/class") { ClassSelection() } }) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) {
            ButtonName(tr("クラス"))
            Text(
                if (classes.isEmpty()) tr("未選択") else TimetableDisplayText.classNames(classes),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.titleMedium,
            )
        }
        if (scope.needs == SyllabusScope.Needs.department) {
            PhraseText(tr("追加クラスで学科を選んでください"), listOf("追加クラスで", "学科を", "選んでください"))
        }
    }
}

/**
 * A small note whose lines end only between [phrases], on every Android version. The text itself stays
 * as it is for screen readers. A text that does not consist of the phrases, as in English, wraps at its words.
 */
@Composable
private fun PhraseText(text: String, phrases: List<String>) {
    val style = MaterialTheme.typography.bodySmall
    val measurer = rememberTextMeasurer()
    var width by remember { mutableIntStateOf(0) }
    val shown = remember(text, phrases, style, measurer, width) {
        if (width == 0 || phrases.joinToString("") != text) return@remember AnnotatedString(text)
        val lines = mutableListOf<String>()
        for (phrase in phrases) {
            val longer = lines.lastOrNull()?.plus(phrase)
            if (longer != null && measurer.measure(longer, style, softWrap = false).size.width <= width) lines[lines.lastIndex] = longer
            else lines += phrase
        }
        // Each paragraph starts a line without a character of its own.
        buildAnnotatedString { lines.forEach { line -> withStyle(ParagraphStyle()) { append(line) } } }
    }
    Text(
        shown,
        Modifier.fillMaxWidth().onSizeChanged { width = it.width },
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        style = style,
    )
}

@Composable
private fun ButtonName(text: String) = Text(text, textAlign = TextAlign.Center, style = MaterialTheme.typography.titleMedium)

@Composable
private fun StudyButton(
    @DrawableRes icon: Int, tag: String, modifier: Modifier, onClick: () -> Unit, label: @Composable ColumnScope.() -> Unit,
) = Surface(
    onClick,
    modifier.testTag(tag).semantics { role = Role.Button },
    shape = MaterialTheme.shapes.extraLarge,
    color = MaterialTheme.colorScheme.surfaceContainer,
) {
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(painterResource(icon), contentDescription = null, Modifier.size(32.dp), tint = MaterialTheme.colorScheme.primary)
        label()
    }
}

@Composable
private fun ClassSelection() {
    val setting = LocalApplicationData.current.preferences.timetableSelectedClasses
    val value by setting.flow.collectAsStateWithLifecycle()
    TimetablePrimaryClassSelection(TimetableSchedule.selectableClasses, value, { setting.value = it })
}
