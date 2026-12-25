package jp.n624.takupoke.android.materials

import androidx.compose.foundation.layout.RowScope
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import jp.n624.takupoke.android.shell.ButtonRow
import jp.n624.takupoke.android.shell.FormScreen
import jp.n624.takupoke.android.shell.InlineWarning
import jp.n624.takupoke.android.shell.ListRow
import jp.n624.takupoke.android.shell.NavigationRow
import jp.n624.takupoke.android.shell.Section
import jp.n624.takupoke.android.status.StatusRow
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Source
import jp.n624.takupoke.core.status.StatusPresentation

/** One of the four files. Without a selected file the row opens the picker, otherwise the file's detail. */
internal data class MaterialFile(
    val source: Source,
    val status: StatusPresentation,
    val isSelected: Boolean = false,
    /** Null also when the selected file's name is not known. */
    val name: String? = null,
    val canSelect: Boolean = true,
)

/** The saved data behind two of the files. */
internal data class SavedFilesState(
    val ready: Boolean = true,
    val busy: Boolean = false,
    val message: String? = null,
    /** The last operation failed without a file of its own to show it on. */
    val failed: Boolean = false,
)

internal data class MaterialsState(
    val files: List<MaterialFile>,
    val materials: SavedFilesState = SavedFilesState(),
    val specials: SavedFilesState = SavedFilesState(),
    val wasPartiallyRecovered: Boolean = false,
    val setupMode: Boolean = false,
)

internal class MaterialsActions(
    val chooseFile: (Source) -> Unit = {},
    val openFile: (Source) -> Unit = {},
    val reloadMaterials: () -> Unit = {},
    val reloadSpecials: () -> Unit = {},
    val openOneDriveHelp: () -> Unit = {},
    val openSchoolEvents: () -> Unit = {},
)

@Composable
internal fun MaterialsContent(
    state: MaterialsState,
    actions: MaterialsActions,
    menu: @Composable RowScope.() -> Unit = {},
    refreshControls: @Composable () -> Unit = {},
) = FormScreen(tr("時間割ファイル"), actions = { if (!state.setupMode) menu() }) {
    if (state.setupMode) {
        Section(tr("ファイルを選ぶ")) {
            ListRow {
                Text(tr("通常時間割のPDFと時間割変更のExcelファイルを選びます。選択後、自動で解析します。"))
                Text(tr("試験時間割・試験返却時間割のPDFは、手元にある場合に選んでください。"))
            }
            NavigationRow(tr("OneDriveの準備"), onClick = actions.openOneDriveHelp)
        }
    }
    Section(tr("更新確認")) { refreshControls() }
    if (state.wasPartiallyRecovered) {
        Section(tr("保存データ")) {
            ListRow { InlineWarning(tr("使える資料を復旧しました。読み取れなかった保存データは端末内に保全しています。")) }
        }
    }
    ReloadSection(state.materials, actions.reloadMaterials)
    ReloadSection(state.specials, actions.reloadSpecials)
    Section(
        tr("時間割ファイル"),
        footer = tr("選択済みの行を開くと、確認日時や解析結果、再取得・選び直しの操作を確認できます。"),
    ) {
        state.files.forEach { FileRow(it, actions) }
    }
    FailureSection(tr("通常時間割・時間割変更"), state.materials)
    FailureSection(tr("試験・返却時間割"), state.specials)
    if (state.setupMode) {
        Section { NavigationRow(tr("学校行事を取得"), onClick = actions.openSchoolEvents) }
    }
}

@Composable
private fun ReloadSection(saved: SavedFilesState, reload: () -> Unit) {
    if (saved.ready || saved.busy) return
    Section(tr("保存データ")) {
        saved.message?.let { ListRow { InlineWarning(it) } }
        ButtonRow(tr("保存情報を再読み込み"), onClick = reload)
    }
}

@Composable
private fun FailureSection(title: String, saved: SavedFilesState) {
    if (!saved.ready || !saved.failed || saved.message == null) return
    Section(title) { ListRow { InlineWarning(saved.message) } }
}

@Composable
private fun FileRow(file: MaterialFile, actions: MaterialsActions) {
    val title = file.source.title
    val label = tr(if (file.isSelected) "%@の詳細を見る" else "%@のファイルを選ぶ", title)
    val enabled = file.isSelected || file.canSelect
    val value = listOfNotNull(file.name, file.status.title, file.status.detail).joinToString(tr("、"))
    StatusRow(
        title,
        file.status,
        Modifier.testTag("material-row-${file.source.rawValue}").alpha(if (enabled) 1f else 0.5f).semantics {
            contentDescription = label
            stateDescription = value
            if (!enabled) disabled()
        },
        subtitle = if (file.isSelected) file.name else tr("ファイルを選ぶ"),
        onClick = when {
            file.isSelected -> ({ actions.openFile(file.source) })
            enabled -> ({ actions.chooseFile(file.source) })
            else -> null
        },
    )
}
