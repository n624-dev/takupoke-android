package jp.n624.takupoke.android.materials

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import jp.n624.takupoke.android.shell.LocalNavigator
import jp.n624.takupoke.android.shell.Navigator
import jp.n624.takupoke.android.shell.TakupokeTheme
import jp.n624.takupoke.core.l10n.AppLanguage
import jp.n624.takupoke.core.l10n.L10n
import jp.n624.takupoke.core.materials.AcquisitionAttempt
import jp.n624.takupoke.core.materials.FileCheckRun
import jp.n624.takupoke.core.materials.FileOperationState
import jp.n624.takupoke.core.materials.FilePipeline
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Source
import jp.n624.takupoke.core.status.StatusPresentation
import jp.n624.takupoke.core.status.StatusPresentation.Tone
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.time.Instant
import java.util.UUID

/** Made-up file names and states; no saved file and no picker is used. */
class MaterialsViewTest {
    @get:Rule val compose = createComposeRule()

    @Before fun useJapanese() {
        L10n.language = AppLanguage.JAPANESE
    }

    private fun show(content: @Composable () -> Unit) = compose.setContent {
        TakupokeTheme { CompositionLocalProvider(LocalNavigator provides Navigator(), content = content) }
    }

    private val unselected = StatusPresentation("未選択", Tone.neutral)
    private fun files(canSelect: Boolean = true) = listOf(
        MaterialFile(Source.timetable, StatusPresentation("解析済み", Tone.good), isSelected = true, name = "架空時間割.pdf"),
        MaterialFile(Source.changes, unselected, canSelect = canSelect),
        MaterialFile(Source.exam, unselected, canSelect = canSelect),
        MaterialFile(Source.examReturn, unselected, canSelect = canSelect),
    )

    @Test fun selectedFileOpensItsDetailAndOthersOpenThePicker() {
        val opened = mutableListOf<Source>()
        val chosen = mutableListOf<Source>()
        show { MaterialsContent(MaterialsState(files()), MaterialsActions(chooseFile = { chosen += it }, openFile = { opened += it })) }
        compose.onNodeWithTag("material-row-timetable").performScrollTo()
            .assert(hasContentDescription("通常時間割の詳細を見る"))
            .assert(hasStateDescription("架空時間割.pdf、解析済み"))
            .performClick()
        for (source in listOf(Source.changes, Source.exam, Source.examReturn)) {
            compose.onNodeWithTag("material-row-${source.rawValue}").performScrollTo()
                .assert(hasContentDescription("${source.title}のファイルを選ぶ"))
                .performClick()
        }
        compose.runOnIdle {
            assertEquals(listOf(Source.timetable), opened)
            assertEquals(listOf(Source.changes, Source.exam, Source.examReturn), chosen)
        }
    }

    @Test fun filesCannotBeChosenDuringAnOperationButTheirDetailsOpen() {
        val chosen = mutableListOf<Source>()
        show { MaterialsContent(MaterialsState(files(canSelect = false)), MaterialsActions(chooseFile = { chosen += it })) }
        compose.onNodeWithTag("material-row-changes").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("material-row-timetable").performScrollTo().assertIsEnabled()
        compose.runOnIdle { assertEquals(emptyList<Source>(), chosen) }
    }

    @Test fun unreadableSavedDataCanBeLoadedAgain() {
        var reloaded = 0
        val state = MaterialsState(
            files(),
            materials = SavedFilesState(ready = false, message = "架空の保存エラー", failed = true),
            wasPartiallyRecovered = true,
        )
        show { MaterialsContent(state, MaterialsActions(reloadMaterials = { reloaded++ })) }
        compose.onNodeWithText("架空の保存エラー").assertExists()
        compose.onNodeWithText("使える資料を復旧しました。読み取れなかった保存データは端末内に保全しています。").assertExists()
        // The same message is not repeated as a failed operation.
        compose.onAllNodesWithText("通常時間割・時間割変更").assertCountEquals(0)
        compose.onNodeWithText("保存情報を再読み込み").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, reloaded) }
    }

    @Test fun setupExplainsTheFilesWithoutLinksToOtherSteps() {
        show {
            MaterialsContent(
                MaterialsState(files(), setupMode = true),
                MaterialsActions(),
                menu = { FileRefreshMenu(paused = false, busy = false, pause = {}, resume = {}) },
            )
        }
        compose.onAllNodesWithTag("file-refresh-menu").assertCountEquals(0)
        compose.onNodeWithText("OneDriveの準備").assertDoesNotExist()
        compose.onNodeWithText("学校行事を取得").assertDoesNotExist()
        compose.onNodeWithText("OneDriveに追加したフォルダーから、通常時間割のPDFと時間割変更のExcelファイルを選びます。選択後、自動で解析します。").assertExists()
        compose.onNodeWithText("試験時間割・試験返却時間割のPDFは、手元にある場合に選んでください。").assertExists()
    }

    @Test fun pausedChecksResumeFromTheMenuAndTheList() {
        var paused by mutableStateOf(false)
        val ready = FileOperationState(ready = true)
        show {
            MaterialsContent(
                MaterialsState(files()), MaterialsActions(),
                menu = { FileRefreshMenu(paused, busy = false, pause = { paused = true }, resume = { paused = false }) },
            ) {
                val operation = ready.copy(automaticChecksSuspended = paused)
                FileRefreshControls(FileRefreshState(emptyList(), operation, operation), check = {}, cancel = {}, resume = { paused = false })
            }
        }
        compose.onAllNodesWithTag("files-resume").assertCountEquals(0)
        compose.onNodeWithTag("file-refresh-menu").performClick()
        compose.onNodeWithText("自動確認を一時停止").performClick()
        compose.onNodeWithText("自動確認を一時停止しています。次にアプリを開き直すと再開します。").performScrollTo().assertExists()
        compose.onNodeWithTag("files-resume").performScrollTo().performClick()
        compose.onAllNodesWithTag("files-resume").assertCountEquals(0)
    }

    @Test fun checkShowsProgressWithCancelAndThenItsResult() {
        val started = Instant.parse("2033-04-01T00:00:00Z")
        val running = FileCheckRun(sources = listOf(Source.timetable, Source.changes), startedAt = started)
        val ready = FileOperationState(ready = true)
        var state by mutableStateOf(
            FileRefreshState(emptyList(), ready.copy(busy = true), ready, hasSelection = true, run = running),
        )
        var cancelled = 0
        show { MaterialsContent(MaterialsState(files()), MaterialsActions()) { FileRefreshControls(state, {}, { cancelled++ }, {}) } }
        compose.onNodeWithTag("files-check-selected").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("更新を確認中 — 0/2ファイル完了").assertExists()
        compose.onNodeWithTag("files-cancel").performScrollTo().performClick()
        val finished = running.cancel(running.sources.toSet(), started.plusSeconds(1))
        compose.runOnIdle {
            assertEquals(1, cancelled)
            state = state.copy(materials = ready, run = finished)
        }
        compose.onNodeWithText("更新確認を中止しました。0/2ファイルの確認が完了しています。").assertExists()
        compose.onAllNodesWithTag("files-cancel").assertCountEquals(0)
        compose.onNodeWithTag("files-check-selected").performScrollTo().assertIsEnabled()
    }

    @Test fun nothingSelectedMeansNothingToCheck() {
        val ready = FileOperationState(ready = true)
        show { MaterialsContent(MaterialsState(files()), MaterialsActions()) { FileRefreshControls(FileRefreshState(emptyList(), ready, ready), {}, {}, {}) } }
        compose.onNodeWithTag("files-check-selected").performScrollTo().assertIsNotEnabled()
    }

    @Test fun failedMonitoringNamesTheFiles() {
        show { MaterialsContent(MaterialsState(files()), MaterialsActions()) { FileMonitorWarning(listOf(Source.changes, Source.exam)) } }
        compose.onNodeWithText(
            "時間割変更、試験時間割の変更を自動で確認できません。「このファイルの更新を確認」で確認してください。",
        ).assertExists()
    }

    @Test fun savedAttemptShowsHowItEnded() {
        val date = Instant.parse("2033-04-01T00:00:00Z")
        show {
            MaterialsContent(MaterialsState(files()), MaterialsActions()) {
                LatestFileAttemptRow(null, AcquisitionAttempt(date, failure = "架空の失敗", cancelled = false))
            }
        }
        compose.onNodeWithText("失敗しました", substring = true).assertExists()
    }

    @Test fun localReviewKeepsTheLastCheckButReacquisitionReplacesIt() {
        val date = Instant.parse("2033-04-01T00:00:00Z")
        val local = FilePipeline.Status(
            UUID.randomUUID(), UUID.randomUUID(), FilePipeline.Reason.review, FilePipeline.Stage.succeeded,
            startedAt = date, finishedAt = date.plusSeconds(60), requestFinishedAt = date.plusSeconds(60),
        )
        var status by mutableStateOf(local)
        show {
            MaterialsContent(MaterialsState(files()), MaterialsActions()) {
                LatestFileAttemptRow(status, AcquisitionAttempt(date))
            }
        }
        compose.onNodeWithText("確認しました", substring = true).assertExists()
        compose.runOnIdle { status = local.copy(reason = FilePipeline.Reason.manual) }
        compose.onNodeWithText("確認しました", substring = true).assertExists()
        compose.runOnIdle { status = local.copy(stage = FilePipeline.Stage.failed, attemptedAcquisition = true) }
        compose.onNodeWithText("失敗しました", substring = true).assertExists()
        compose.runOnIdle { status = local.copy(acquiredThisAttempt = true) }
        compose.onNodeWithText("更新しました", substring = true).assertExists()
    }
}
