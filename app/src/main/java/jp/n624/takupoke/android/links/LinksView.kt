package jp.n624.takupoke.android.links

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import jp.n624.takupoke.android.R
import jp.n624.takupoke.android.shell.ButtonRow
import jp.n624.takupoke.android.shell.InlineWarning
import jp.n624.takupoke.android.shell.ListRow
import jp.n624.takupoke.android.shell.LoadingRow
import jp.n624.takupoke.android.shell.LocalNavigator
import jp.n624.takupoke.android.shell.ScreenScaffold
import jp.n624.takupoke.android.shell.Section
import jp.n624.takupoke.android.shell.VerticalFoldReader
import jp.n624.takupoke.android.shell.horizontalSizeClass
import jp.n624.takupoke.core.common.AdaptiveLayout
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.links.LinkAccess
import jp.n624.takupoke.core.links.LinkItem
import jp.n624.takupoke.core.links.LinkSearch
import jp.n624.takupoke.core.links.LinksModel
import jp.n624.takupoke.core.links.SavedLinks
import kotlinx.coroutines.launch

/** The hits belong to exactly this list, query and set of hidden links. */
private data class SearchRequest(val query: String, val list: SavedLinks?, val hidden: Set<String>)
private class CompletedSearch(val request: SearchRequest, val hits: List<LinkSearch.Hit>)

@Composable
fun LinksView(model: LinksModel) {
    val state by model.state.collectAsStateWithLifecycle()
    val preferences by model.preferences.collectAsStateWithLifecycle()
    val campus by model.feeds.getValue(LinkAccess.campus).state.collectAsStateWithLifecycle()
    val navigator = LocalNavigator.current
    var query by rememberSaveable { mutableStateOf("") }
    val request = remember(query, state.current, preferences.preferences.hiddenIDs) {
        SearchRequest(LinkSearch.normalize(query), state.current, preferences.preferences.hiddenIDs)
    }
    var completed by remember { mutableStateOf<CompletedSearch?>(null) }
    LaunchedEffect(request) {
        completed = model.search(request.query, request.hidden)?.let { CompletedSearch(request, it) }
    }
    LaunchedEffect(model) { model.refresh() }

    ScreenScaffold(
        tr("リンク"),
        actions = {
            IconButton(onClick = { navigator.push("links/hidden") { HiddenLinksView(model) } }) {
                Icon(painterResource(R.drawable.ic_links_hidden), tr("非表示のリンク"))
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            SearchField(query, tr("リンクを検索")) { query = it }
            VerticalFoldReader(Modifier.weight(1f)) { fold ->
                BoxWithConstraints {
                    val columns = AdaptiveLayout.linkColumns(horizontalSizeClass(), maxWidth.value.toDouble(), fold != null)
                    LazyColumn(Modifier.fillMaxSize()) {
                        item(key = "status") { LinksStatus(model, campus.message?.takeIf { campus.failed }) }
                        val list = state.current ?: return@LazyColumn
                        if (request.query.isNotEmpty()) {
                            listHeader(tr("検索結果"))
                            val hits = completed?.takeIf { it.request == request }?.hits
                            when {
                                hits == null -> item { LoadingRow(tr("検索中⋯")) }
                                hits.isEmpty() -> listNote(tr("該当するリンクがありません。"))
                                else -> linkRows(hits.map { it.item to it.category }, columns, model)
                            }
                        } else {
                            val categories = list.payload.categories.map { category ->
                                category to category.buttons.filter { it.visible && !preferences.isHidden(it.id) }
                            }.filter { it.second.isNotEmpty() }
                            categories.forEach { (category, links) ->
                                listHeader(category.label)
                                linkRows(links.map { it to null }, columns, model)
                            }
                            if (categories.isEmpty()) listNote(tr("表示できるリンクがありません。"))
                            if (campus.current == null && model.needsSchoolNetwork) {
                                listNote(tr("学内ネットワークに接続すると、学内限定のリンクも表示されます。"))
                            } else if (model.campusUnavailable) {
                                listNote(tr("学内限定のリンクを取得できませんでした。"))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun SearchField(
    query: String, placeholder: String, modifier: Modifier = Modifier, change: (String) -> Unit,
) = OutlinedTextField(
    query,
    change,
    modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
    placeholder = { Text(placeholder) },
    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
    trailingIcon = {
        if (query.isNotEmpty()) {
            IconButton(onClick = { change("") }) { Icon(Icons.Default.Clear, tr("検索をクリア")) }
        }
    },
    singleLine = true,
    shape = MaterialTheme.shapes.extraLarge,
)

/** What is wrong with the list or its settings, and the way to download it. */
@Composable
private fun LinksStatus(model: LinksModel, campusError: String?) {
    val state by model.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        LinksPreferencesWarning(model)
        val failure = state.message ?: campusError
        if (state.current == null || failure != null) {
            Section {
                if (state.current == null && (state.busy || !state.ready && !state.failed)) {
                    LoadingRow(tr("一覧を取得中⋯"))
                } else {
                    ListRow {
                        if (failure != null) InlineWarning(failure)
                        else Text(tr("一覧はまだ取得されていません。"), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    ButtonRow(tr("再試行"), enabled = !state.busy) { scope.launch { model.refresh(force = true) } }
                }
            }
        }
    }
}

internal fun LazyListScope.listHeader(title: String) = item(contentType = "header") {
    Text(
        title,
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp).semantics { heading() },
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

internal fun LazyListScope.listNote(text: String) = item {
    Text(text, Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** Links with an optional subtitle in equal columns; only a single column can be swiped. */
internal fun LazyListScope.linkRows(links: List<Pair<LinkItem, String?>>, columns: Int, model: LinksModel) =
    items(links.chunked(columns), key = { "link:${it.first().first.id}" }, contentType = { "links" }) { row ->
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            row.forEach { (item, subtitle) ->
                LinkRow(item, model, Modifier.weight(1f), subtitle, swipeEnabled = columns == 1)
            }
            repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
        }
    }

@Composable
private fun HiddenLinksView(model: LinksModel) {
    val state by model.state.collectAsStateWithLifecycle()
    val preferences by model.preferences.collectAsStateWithLifecycle()
    val hidden = state.current?.payload?.categories.orEmpty().flatMap { it.buttons }
        .filter { it.visible && preferences.isHidden(it.id) }
    ScreenScaffold(tr("非表示のリンク")) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding)) {
            if (hidden.isEmpty()) listNote(tr("非表示のリンクはありません。"))
            items(hidden, key = { it.id }) { item ->
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(item.label, Modifier.weight(1f))
                    TextButton(onClick = { model.restore(item.id) }, enabled = preferences.ready) { Text(tr("再表示")) }
                }
            }
        }
    }
}

/** Shown wherever links appear when the user's link settings could not be read or saved. */
@Composable
fun LinksPreferencesWarning(model: LinksModel) {
    val preferences by model.preferences.collectAsStateWithLifecycle()
    val message = preferences.error ?: return
    Section(tr("一覧の個人設定")) {
        ListRow { InlineWarning(message) }
        ButtonRow(tr("一覧の個人設定を再読み込み"), onClick = model::reloadPreferences)
    }
}

/** The favourites and recommendations of Home; nothing while both are empty. */
@Composable
fun HomeLinkSections(model: LinksModel) {
    val state by model.state.collectAsStateWithLifecycle()
    val preferences by model.preferences.collectAsStateWithLifecycle()
    val saved = state.current
    val favorites = remember(saved, preferences) { preferences.visibleFavorites(saved) }
    val recommendations = remember(saved, preferences) { preferences.visibleRecommendations(saved) }
    if (favorites.isNotEmpty()) Section(tr("お気に入り")) { favorites.forEach { LinkRow(it, model) } }
    if (recommendations.isNotEmpty()) Section(tr("おすすめ")) { recommendations.forEach { LinkRow(it, model) } }
}
