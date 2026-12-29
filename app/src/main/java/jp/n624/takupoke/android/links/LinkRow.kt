package jp.n624.takupoke.android.links

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import jp.n624.takupoke.android.R
import jp.n624.takupoke.android.shell.LocalApplicationData
import jp.n624.takupoke.core.common.SchoolDate
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.links.LinkItem
import jp.n624.takupoke.core.links.LinkOpeningMode
import jp.n624.takupoke.core.links.LinkPreferencesState
import jp.n624.takupoke.core.links.LinksModel
import jp.n624.takupoke.core.links.SyllabusLinkPolicy

internal object LinkPalette {
    /** Colour ID and its display key, in the order of the menu. */
    val names = listOf(
        "sky" to "スカイ", "blue" to "ブルー", "emerald" to "エメラルド", "green" to "グリーン", "amber" to "アンバー",
        "yellow" to "イエロー", "orange" to "オレンジ", "rose" to "ローズ", "red" to "レッド", "indigo" to "インディゴ",
        "purple" to "パープル", "pink" to "ピンク", "teal" to "ティール", "slate" to "スレート", "gray" to "グレー",
    )

    private val colors = mapOf(
        "sky" to Color(0xFF14A6E8), "blue" to Color(0xFF007AFF), "emerald" to Color(0xFF05A36E),
        "green" to Color(0xFF34C759), "amber" to Color(0xFFD98008), "yellow" to Color(0xFFFFCC00),
        "orange" to Color(0xFFFF9500), "rose" to Color(0xFFE04061), "red" to Color(0xFFFF3B30),
        "indigo" to Color(0xFF5856D6), "purple" to Color(0xFFAF52DE), "pink" to Color(0xFFFF2D55),
        "teal" to Color(0xFF30B0C7), "slate" to Color(0xFF61708A),
    )

    fun color(id: String): Color = colors[id] ?: Color(0xFF8E8E93)
}

/** One link: tap opens it, a long press shows its menu. [swipeEnabled] is off where rows stand side by side. */
@Composable
fun LinkRow(
    item: LinkItem, model: LinksModel, modifier: Modifier = Modifier, subtitle: String? = null, swipeEnabled: Boolean = false,
) {
    val preferences by model.preferences.collectAsStateWithLifecycle()
    val settings = LocalApplicationData.current.preferences
    val context = LocalContext.current
    var openFailed by remember { mutableStateOf(false) }

    fun open(opposite: Boolean) {
        val url = item.url?.let {
            SyllabusLinkPolicy.resolve(item, it, settings.syllabusDepartmentID.value, SchoolDate.today().year)
        }
        val mode = LinkOpeningMode.of(settings.linkOpeningMode.value)
        openFailed = url == null || !LinkOpener.open(context, url, mode.destination(url, opposite))
    }

    if (swipeEnabled && preferences.ready) {
        SwipeActions(item, preferences.isFavorite(item.id), model, modifier) {
            LinkRowContent(item, subtitle, model, preferences, ::open)
        }
    } else {
        Box(modifier) { LinkRowContent(item, subtitle, model, preferences, ::open) }
    }
    if (openFailed) {
        OpenFailedDialog(tr("リンクを開けませんでした"), tr("対応するアプリが入っているか確認してください。")) { openFailed = false }
    }
}

@Composable
internal fun OpenFailedDialog(title: String, message: String?, dismiss: () -> Unit) = AlertDialog(
    onDismissRequest = dismiss,
    confirmButton = { TextButton(onClick = dismiss) { Text(tr("閉じる")) } },
    title = { Text(title) },
    text = message?.let { { Text(it) } },
)

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LinkRowContent(
    item: LinkItem, subtitle: String?, model: LinksModel, preferences: LinkPreferencesState, open: (Boolean) -> Unit,
) {
    var menuShown by remember { mutableStateOf(false) }
    Box {
        Row(
            Modifier.fillMaxWidth()
                .combinedClickable(
                    role = Role.Button,
                    onLongClickLabel = tr("リンクのメニューを表示"),
                    onLongClick = { menuShown = true },
                    onClick = { open(false) },
                )
                .heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier.size(34.dp).background(LinkPalette.color(preferences.color(item)), RoundedCornerShape(9.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(painterResource(R.drawable.ic_links_link), null, Modifier.size(20.dp), tint = Color.White)
            }
            Column(Modifier.weight(1f)) {
                Text(item.label)
                item.note?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                if (subtitle != null) {
                    Text(
                        subtitle, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (preferences.isFavorite(item.id)) {
                Icon(Icons.Default.Star, tr("お気に入り"), Modifier.size(20.dp), tint = Color(0xFFE0A800))
            }
            Icon(
                painterResource(R.drawable.ic_links_open), null, Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        LinkMenu(item, model, preferences, menuShown, { menuShown = false }) { open(true) }
    }
}

@Composable
private fun LinkMenu(
    item: LinkItem, model: LinksModel, preferences: LinkPreferencesState,
    shown: Boolean, dismiss: () -> Unit, openOpposite: () -> Unit,
) {
    var choosingColor by remember(shown) { mutableStateOf(false) }
    val settings = LocalApplicationData.current.preferences
    val mode by settings.linkOpeningMode.flow.collectAsStateWithLifecycle()

    @Composable
    fun Entry(title: String, icon: (@Composable () -> Unit)? = null, keepOpen: Boolean = false, action: () -> Unit) =
        DropdownMenuItem(
            text = { Text(title) },
            onClick = {
                if (!keepOpen) dismiss()
                action()
            },
            leadingIcon = icon,
        )

    DropdownMenu(shown, onDismissRequest = dismiss) {
        if (choosingColor) {
            LinkPalette.names.forEach { (id, name) ->
                val swatch = @Composable {
                    Box(Modifier.size(20.dp).background(LinkPalette.color(id), RoundedCornerShape(6.dp)), Alignment.Center) {
                        if (preferences.color(item) == id) Icon(Icons.Default.Check, null, Modifier.size(16.dp), tint = Color.White)
                    }
                }
                Entry(tr(name), swatch) { model.setColor(id, item.id) }
            }
            if (item.id in preferences.preferences.colorOverrides) {
                Entry(tr("既定色に戻す")) { model.setColor(null, item.id) }
            }
            return@DropdownMenu
        }
        if (item.url?.scheme.equals("https", ignoreCase = true)) {
            val external = LinkOpeningMode.of(mode) == LinkOpeningMode.external
            Entry(if (external) tr("アプリ内で開く") else tr("デフォルトのブラウザで開く"), action = openOpposite)
        }
        if (preferences.ready) {
            val favorite = preferences.isFavorite(item.id)
            Entry(if (favorite) tr("お気に入りを解除") else tr("お気に入りに追加")) { model.toggleFavorite(item.id) }
            Entry(tr("色を変更"), keepOpen = true) { choosingColor = true }
            Entry(tr("非表示")) { model.hide(item.id) }
        }
    }
}

/** Swiping right changes the favourite, swiping left hides the link. The menu offers both to TalkBack. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SwipeActions(
    item: LinkItem, favorite: Boolean, model: LinksModel, modifier: Modifier, content: @Composable () -> Unit,
) {
    val swipe = rememberSwipeToDismissBoxState()
    LaunchedEffect(swipe.currentValue) {
        val direction = swipe.currentValue
        if (direction == SwipeToDismissBoxValue.Settled) return@LaunchedEffect
        // Reset first: a hidden link must not hide itself again when it is restored.
        swipe.snapTo(SwipeToDismissBoxValue.Settled)
        if (direction == SwipeToDismissBoxValue.StartToEnd) model.toggleFavorite(item.id) else model.hide(item.id)
    }
    SwipeToDismissBox(
        state = swipe,
        modifier = modifier,
        backgroundContent = {
            val hides = swipe.dismissDirection == SwipeToDismissBoxValue.EndToStart
            val colors = MaterialTheme.colorScheme
            Box(
                Modifier.fillMaxSize().background(if (hides) colors.errorContainer else colors.secondaryContainer)
                    .padding(horizontal = 20.dp).clearAndSetSemantics {},
                contentAlignment = if (hides) Alignment.CenterEnd else Alignment.CenterStart,
            ) {
                Text(
                    if (hides) tr("非表示") else if (favorite) tr("解除") else tr("お気に入り"),
                    color = if (hides) colors.onErrorContainer else colors.onSecondaryContainer,
                )
            }
        },
    ) {
        Box(Modifier.background(MaterialTheme.colorScheme.background)) { content() }
    }
}
