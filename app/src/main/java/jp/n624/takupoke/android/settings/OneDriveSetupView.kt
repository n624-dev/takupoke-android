package jp.n624.takupoke.android.settings

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import jp.n624.takupoke.android.links.LinkOpener
import jp.n624.takupoke.android.links.OpenFailedDialog
import jp.n624.takupoke.android.shell.ButtonRow
import jp.n624.takupoke.android.shell.FormScreen
import jp.n624.takupoke.android.shell.InlineWarning
import jp.n624.takupoke.android.shell.ListRow
import jp.n624.takupoke.android.shell.LoadingRow
import jp.n624.takupoke.android.shell.LocalApplicationData
import jp.n624.takupoke.android.shell.Section
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.links.LinkAccess
import jp.n624.takupoke.core.links.LinkOpeningMode
import kotlinx.coroutines.launch

@Composable
internal fun OneDriveSetupView() = FormScreen(tr("OneDriveの準備")) {
    Section(tr("学校のファイルをOneDriveに追加する")) {
        Instruction(1, tr("下のボタンで学校のファイル一覧を開き、学校アカウントでサインインします。"))
        FileListButton()
        Instruction(2, tr("「ドキュメント」の右にある「⋯」を押します。")) {
            Figure {
                FigureRow("デンパポータル", secondary = true)
                FigureRow(tr("ドキュメント"), menu = true)
            }
        }
        Instruction(3, tr("「OneDrive へのショートカットの追加」を選びます。")) {
            Figure {
                FigureRow(tr("OneDrive へのショートカットの追加"), "↗", target = true)
                FigureRow(tr("クイック アクセスにピン留めする"), "📌", secondary = true)
                FigureRow(tr("Excel にエクスポート"), "▦", secondary = true)
            }
        }
        Instruction(4, tr("「ショートカット」か「マイ ファイル」を選びます。どちらでも構いません。")) {
            Figure {
                Column(Modifier.target()) {
                    FigureRow(tr("ショートカット"), "↗")
                    FigureRow(tr("マイ ファイル"), "📁")
                }
            }
        }
    }
    Section(tr("この端末で開けるようにする"), footer = tr("ほかのアプリに切り替えても、このページから続けられます。")) {
        OneDriveDeviceInstructions(showFigures = true)
    }
}

@Composable
private fun FileListButton() {
    val data = LocalApplicationData.current
    val links = data.links
    val feed by links.feeds.getValue(LinkAccess.public).state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var openFailed by remember { mutableStateOf(false) }
    var refreshing by remember(links) { mutableStateOf(true) }
    LaunchedEffect(links) {
        links.refresh()
        refreshing = false
    }

    // Match the published label even if the user hid the link in the Learning tab.
    val url = feed.current?.payload?.categories?.asSequence()?.flatMap { it.buttons }
        ?.firstOrNull { it.label == "デンパポータル ファイル一覧" }?.url
    when {
        url != null -> ButtonRow(tr("学校のファイル一覧を開く")) {
            val mode = LinkOpeningMode.of(data.preferences.linkOpeningMode.value)
            openFailed = !LinkOpener.open(context, url, mode.destination(url))
        }
        refreshing || feed.busy -> LoadingRow(tr("一覧を取得中⋯"))
        else -> {
            ListRow { InlineWarning(tr("ファイル一覧のリンクを取得できませんでした。")) }
            ButtonRow(tr("再試行")) { scope.launch { links.refresh(force = true) } }
        }
    }
    if (openFailed) {
        OpenFailedDialog(tr("リンクを開けませんでした"), tr("対応するアプリが入っているか確認してください。")) { openFailed = false }
    }
}

@Composable
internal fun OneDriveDeviceInstructions(showFigures: Boolean = false) {
    Instruction(1, tr("OneDriveアプリを開き、学校アカウントでサインインします。"))
    Instruction(2, tr("追加したフォルダー内の対象ファイルの「⋯」から「オフラインで使用可能にする」を選びます。ダウンロードが完了するまで待ってください。")) {
        if (showFigures) {
            Figure {
                FigureRow(tr("通常時間割"), menu = true)
                FigureRow(tr("オフラインで使用可能にする"), "↓", target = true)
            }
        }
    }
    Instruction(3, tr("Androidの「設定」→「アプリ」→「OneDrive」→「バッテリー」で、バックグラウンドの使用を制限していないことを確認します。項目名は端末によって異なります。バッテリーセーバーの使用中は更新が遅れます。"))
    Instruction(4, tr("ファイルの選択画面では、左上のメニューからOneDriveを選べます。表示されない場合は、OneDriveアプリを入れてサインインしてください。"))
}

@Composable
private fun Instruction(number: Int, text: String, figure: @Composable () -> Unit = {}) {
    ListRow(Modifier.semantics(mergeDescendants = true) {}) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(number.toString(), color = MaterialTheme.colorScheme.onSurfaceVariant)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(text)
                figure()
            }
        }
    }
}

// The instruction already describes the drawing. Keep its labels and controls out of TalkBack.
@Composable
private fun Figure(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.clearAndSetSemantics {}.widthIn(max = 360.dp).fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainerHighest, MaterialTheme.shapes.medium).padding(4.dp),
        content = content,
    )
}

@Composable
private fun Modifier.target() = background(MaterialTheme.colorScheme.surface, MaterialTheme.shapes.small)
    .border(2.dp, MaterialTheme.colorScheme.primary, MaterialTheme.shapes.small)

@Composable
private fun FigureRow(
    title: String, icon: String? = null, menu: Boolean = false, target: Boolean = false, secondary: Boolean = false,
) {
    val color = if (secondary) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface
    Row(
        (if (target) Modifier.target() else Modifier).fillMaxWidth().heightIn(min = 38.dp).padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (icon != null) Text(icon, color = color)
        Text(
            title, Modifier.weight(1f), color = color, style = MaterialTheme.typography.bodyMedium,
            fontWeight = if (secondary) FontWeight.Normal else FontWeight.SemiBold,
        )
        if (menu) {
            Canvas(Modifier.target().size(36.dp, 30.dp)) {
                for (i in -1..1) drawCircle(color, 2.dp.toPx(), center + Offset(i * 7.dp.toPx(), 0f))
            }
        }
    }
}
