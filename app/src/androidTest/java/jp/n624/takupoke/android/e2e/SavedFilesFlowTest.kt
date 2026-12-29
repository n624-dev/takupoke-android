package jp.n624.takupoke.android.e2e

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import java.io.File
import jp.n624.takupoke.android.testing.*
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.common.SchoolDataRetention
import jp.n624.takupoke.core.common.schoolYear
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.special.SpecialScheduleKind
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class SavedFilesFlowTest {
    @get:Rule val compose = createEmptyComposeRule()
    private var test = TestData(SampleData.network())
    private val root get() = test.context.noBackupFilesDir
    private val marker get() = File(root, "school-data-period.json")
    private val files = mapOf("timetable" to "通常時間割", "changes" to "時間割変更", "exam" to "試験時間割", "examReturn" to "試験返却時間割")
    private fun back() = compose.tap(hasContentDescription(tr("戻る")))
    private fun click(text: String) = compose.tap(hasText(tr(text)))
    private fun detail(matcher: SemanticsMatcher) {
        compose.onNodeWithTag("detail-list").performScrollToNode(matcher)
        compose.onNode(matcher).assertIsDisplayed()
    }
    private fun open() {
        compose.tap("tab-settings")
        click("時間割ファイル")
    }
    @After fun close() = test.close()

    @Test fun damagedMarkerArchivesExactBytesOnceAndKeepsPublicData() {
        SampleData.fill(test, documents = false)
        test = test.relaunched()
        val bytes = byteArrayOf(0, 17, -1, 3)
        marker.writeBytes(bytes)
        check(File(root, "school-data-period-proof.json").delete())
        val original = File(root, "SchoolMaterials/example.pdf")
        original.parentFile!!.mkdirs()
        val pdf = SampleData.timetablePdf()
        original.writeBytes(pdf)
        val public = File(root, "SchoolEventsAPI/events-${SampleData.today.schoolYear}.json").readBytes()
        LaunchedApp(test).use {
            compose.await(hasText(tr("保存期間の復旧")))
            compose.onNodeWithText(tr("保存期間の記録を復旧しました。期間を確認できない資料は端末に保全しています。")).assertIsDisplayed()
            click("閉じる")
            compose.await("tab-home")
            assertEquals(SchoolDataPeriod.current(), SchoolDataRetention(root).installedPeriod())
            assertFalse(original.exists())
            val archive = File(root, "SchoolDataUnverifiedPeriod").listFiles()!!.single()
            assertArrayEquals(bytes, File(archive, marker.name).readBytes())
            assertArrayEquals(pdf, File(archive, "SchoolMaterials/example.pdf").readBytes())
            assertArrayEquals(public, File(root, "SchoolEventsAPI/events-${SampleData.today.schoolYear}.json").readBytes())
            assertEquals(SampleData.mainClass, test.data.preferences.timetableSelectedClasses.value)
        }
        test = test.relaunched()
        LaunchedApp(test).use {
            compose.await("tab-home")
            compose.onNodeWithText(tr("保存期間の復旧")).assertDoesNotExist()
            assertEquals(1, File(root, "SchoolDataUnverifiedPeriod").listFiles()!!.size)
        }
    }

    @Test fun unreadableMarkerBlocksTabsUntilTheSwitchCanBeConfirmed() {
        test.data.preferences.setupPresented.value = true
        check(marker.mkdir())
        val warning = hasText(tr("保存期間の管理情報を読み込めませんでした。端末のロック状態と保存先を確認して再試行してください。"))
        LaunchedApp(test).use {
            compose.await(warning)
            compose.onNodeWithTag("tab-home").assertDoesNotExist()
            click("再試行")
            compose.await(warning)
            compose.onNodeWithTag("tab-home").assertDoesNotExist()
        }
        test = test.relaunched()
        check(marker.delete())
        marker.writeText(Json.encodeToString(SchoolDataPeriod.serializer(), SchoolDataPeriod(SampleData.today.minusMonths(6))))
        test.data.database.school.write("sample", byteArrayOf(1))
        LaunchedApp(test).use {
            compose.await(hasText(tr("保存データを削除しました")))
            compose.onNodeWithText(tr("保存期間が切り替わりました。ファイルの再選択と授業時刻の再取得が必要です。リンク一覧とシラバスは自動で取得し直します。")).assertIsDisplayed()
            click("あとで")
            compose.await("tab-home")
            compose.onNode(warning).assertDoesNotExist()
            assertNull(test.data.database.school.read("sample"))
            assertEquals(SchoolDataPeriod.current(), SchoolDataRetention(root).installedPeriod())
        }
    }

    @Test fun nativeCancellationReturnsToTheSameStepAndLeavesEverySourceEmpty() {
        SampleData.fill(test, documents = false)
        LaunchedApp(test).use {
            open()
            for (setup in listOf(false, true)) {
                if (setup) {
                    back()
                    click("初期設定")
                    repeat(2) { click("次へ") }
                }
                for ((id, title) in files) {
                    val row = hasTestTag("material-row-$id") and hasContentDescription(tr("%@のファイルを選ぶ", tr(title)))
                    compose.await(row and isEnabled(), unmerged = false)
                    assertEquals(1, answeringFileChooser(null) { compose.tap(row) })
                    compose.onNode(row).assertIsEnabled()
                    compose.onNode(hasContentDescription(tr("%@の詳細を見る", tr(title)))).assertDoesNotExist()
                    if (setup) compose.onNodeWithText("3 / 6").assertIsDisplayed()
                    assertTrue(test.data.materials.state.value.library.records.isEmpty())
                    assertTrue(test.data.specialSchedules.state.value.sources.isEmpty())
                    assertTrue(test.data.specialSchedules.state.value.records.isEmpty())
                }
            }
        }
    }

    @Test fun reselectingFromEveryDetailPreservesAnalysisOnCancelAndReplacesOnlyThatFile() {
        SampleData.fill(test)
        val data = test.data
        fun names() = listOf(MaterialKind.timetable, MaterialKind.changes).map { data.materials.state.value.record(it)!!.originalName } +
            SpecialScheduleKind.entries.map { data.specialSchedules.state.value.records.getValue(it).originalName }
        val expected = names().toMutableList()
        val replacements = listOf(SampleData.timetablePdf("架空新"), SampleData.changesXlsx(replacement = "架空新変更"),
            SampleData.examPdf(prefix = "架空新試験"), SampleData.returnPdf(prefix = "架空新返却"))
        LaunchedApp(test).use {
            open()
            files.entries.forEachIndexed { index, (id, title) ->
                compose.tap("material-row-$id")
                compose.await("detail-list")
                for (part in listOf("state", "file", "actions", "analysis")) detail(hasTestTag("material-$part-section"))
                compose.onNodeWithTag("material-analyze").assertIsEnabled()
                detail(hasText(tr("このファイルの更新を確認")))
                detail(hasText(tr("同じファイルを再取得")))
                if (id == "examReturn") {
                    detail(hasText("架空返却1"))
                    compose.tap(hasText("架空返却1"))
                    detail(hasText(tr("教員")) and hasText("架空教員R"))
                    detail(hasText(tr("教室")) and hasText("架空返却室"))
                    detail(hasTestTag("return-positions-get"))
                    compose.tap("return-positions-get")
                    compose.await("return-positions-copy")
                    detail(hasTestTag("return-positions-copy"))
                    compose.tap("return-positions-copy")
                    detail(hasText(tr("位置情報をコピーしました。")))
                    back()
                }
                val button = hasContentDescription(tr("%@のファイルを選び直す", tr(title)))
                val previous = data.materials.state.value.library
                val special = data.specialSchedules.state.value.records
                repeat(2) {
                    detail(button)
                    assertEquals(1, answeringFileChooser(null) { compose.tap(button) })
                    compose.onNode(button).assertIsEnabled()
                    assertEquals(previous, data.materials.state.value.library)
                    assertEquals(special, data.specialSchedules.state.value.records)
                }
                expected[index] = "replacement-${expected[index]}"
                val file = TestFile(expected[index], replacements[index])
                assertEquals(1, answeringFileChooser(file) { compose.tap(button) })
                compose.waitUntil(10_000) {
                    !data.materials.state.value.busy && !data.specialSchedules.state.value.busy && names() == expected
                }
                detail(hasTestTag("material-state-section"))
                compose.onAllNodesWithText(file.name).onFirst().assertIsDisplayed()
                back()
            }
            assertEquals(expected, names())
        }
    }

    @Test fun unreadableAndMissingOriginalsGiveDifferentGuidanceAndCanBeReopened() {
        SampleData.fill(test)
        val data = test.data
        LaunchedApp(test).use {
            open()
            val originals = mapOf("timetable" to data.materials.state.value.pdfURLs.getValue(MaterialKind.timetable),
                "exam" to data.specialSchedules.state.value.urls.getValue(SpecialScheduleKind.exam),
                "examReturn" to data.specialSchedules.state.value.urls.getValue(SpecialScheduleKind.examReturn))
            for ((id, file) in originals) {
                compose.tap("material-row-$id")
                compose.await("detail-list")
                val bytes = file.readBytes()
                fun view() {
                    detail(hasTestTag("material-show-pdf"))
                    compose.tap("material-show-pdf")
                }
                file.writeText("invalid")
                view()
                compose.await(hasText(tr("PDFを開けませんでした。元の画面に戻ってファイルを確認してください。")))
                compose.onNodeWithTag("saved-pdf-document").assertDoesNotExist()
                compose.tap(hasContentDescription(tr("閉じる")))
                detail(hasContentDescription(tr("%@のファイルを選び直す", tr(files.getValue(id)))))
                if (id == "examReturn") {
                    detail(hasText("架空返却1"))
                    compose.tap(hasText("架空返却1"))
                    detail(hasTestTag("return-positions-get"))
                    compose.tap("return-positions-get")
                    compose.await(hasText(tr("PDFを読み取れませんでした。"), substring = true) and hasText("R421", substring = true))
                    compose.onNodeWithTag("return-positions-copy").assertDoesNotExist()
                    back()
                }
                check(file.delete())
                view()
                compose.await(hasText(tr("保存したPDFを開けませんでした")))
                compose.onNodeWithText(tr("時間割ファイルを再取得するか、選び直してください。")).assertIsDisplayed()
                click("閉じる")
                file.writeBytes(bytes)
                view()
                compose.await("saved-pdf-document")
                compose.tap(hasContentDescription(tr("閉じる")))
                back()
            }
        }
    }
}
