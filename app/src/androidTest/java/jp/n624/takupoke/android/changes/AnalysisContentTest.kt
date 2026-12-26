package jp.n624.takupoke.android.changes

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import java.time.Instant
import jp.n624.takupoke.android.events.SchoolEventsSettingsView
import jp.n624.takupoke.android.materials.LocalMaterialDocumentPicker
import jp.n624.takupoke.android.shell.LocalNavigator
import jp.n624.takupoke.android.shell.Navigator
import jp.n624.takupoke.android.shell.TakupokeTheme
import jp.n624.takupoke.android.testing.AppContent
import jp.n624.takupoke.android.testing.TestData
import jp.n624.takupoke.android.testing.TestFile
import jp.n624.takupoke.android.testing.syntheticWorkbook
import jp.n624.takupoke.android.testing.waitUntil
import jp.n624.takupoke.core.changes.ChangeAnalysis
import jp.n624.takupoke.core.changes.ChangeUnresolvedTargets
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.mapping.ChangePresentation
import jp.n624.takupoke.core.materials.FileCheckRun.Outcome
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Source
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.materials.MaterialLibraryState
import jp.n624.takupoke.core.materials.ScopedMaterialSelection
import jp.n624.takupoke.core.pdf.PDFAnalysis
import jp.n624.takupoke.core.pdf.PDFLesson
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.special.SpecialScheduleLesson
import jp.n624.takupoke.core.special.SpecialScheduleSource
import jp.n624.takupoke.core.special.TimetableLessonNames
import jp.n624.takupoke.core.status.StatusPresentation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

private val status = StatusPresentation.network(null)

class AnalysisContentTest {
    @get:Rule val compose = createComposeRule()

    private fun show(content: @Composable () -> Unit) = compose.setContent { TakupokeTheme(content = content) }
    private fun reveal(text: String) { compose.onNodeWithTag("detail-list").performScrollToNode(hasText(text)) }
    private fun revealTag(tag: String) { compose.onNodeWithTag("detail-list").performScrollToNode(hasTestTag(tag)) }

    @Test fun workbookYearKeepsIncompleteInputOutOfFileSelection() = checkYearDraft(events = false)

    @Test fun eventsYearKeepsIncompleteInputOutOfSettings() = checkYearDraft(events = true)

    private fun checkYearDraft(events: Boolean) = TestData().use { test ->
        val data = test.data
        val preference = if (events) data.preferences.eventsSelectedSchoolYear else data.preferences.changeDefaultSchoolYear
        val visible = mutableStateOf(true)
        val navigator = Navigator()
        lateinit var focus: FocusManager
        val restoration = StateRestorationTester(compose)
        preference.value = "2032"
        restoration.setContent {
            AppContent(data) {
                focus = LocalFocusManager.current
                CompositionLocalProvider(LocalNavigator provides navigator, LocalMaterialDocumentPicker provides {}) {
                    if (visible.value) {
                        if (events) SchoolEventsSettingsView(data.schoolEvents) else ChangeAnalysisView(data.materials, data.mappings)
                    }
                }
            }
        }
        val field = compose.onNodeWithTag(if (events) "events-year" else "change-school-year")
        field.performTextReplacement("203")
        compose.runOnIdle {
            assertEquals("2032", preference.value)
            if (!events) assertEquals(2032, data.materials.automaticChangeSchoolYear)
        }
        restoration.emulateSavedInstanceStateRestore()
        field.assertTextContains("203")
        field.performTextReplacement("2033")
        compose.runOnIdle { visible.value = false }
        compose.runOnIdle {
            assertEquals("2033", preference.value)
            visible.value = true
        }
        field.assertTextContains("2033")
        field.performClick().performTextReplacement("")
        compose.runOnIdle {
            assertEquals("2033", preference.value)
            if (!events) assertEquals(2033, data.materials.automaticChangeSchoolYear)
        }
        field.performTextReplacement("2034")
        compose.runOnIdle { assertEquals("2034", preference.value) }
        field.performTextReplacement("")
        field.performImeAction()
        compose.runOnIdle { assertEquals("", preference.value) }
        field.performClick().performTextReplacement("2035")
        field.performTextReplacement("")
        compose.runOnIdle {
            assertEquals("2035", preference.value)
            focus.clearFocus()
        }
        compose.runOnIdle { assertEquals("", preference.value) }
        field.performTextReplacement("2036")
        field.performTextReplacement("")
        compose.runOnIdle { visible.value = false }
        compose.runOnIdle { assertEquals("", preference.value) }
    }

    @Test fun restoredWorkbookTabAnalyzesWithTheYearShown() = TestData().use { test ->
        val data = test.data
        val model = data.materials
        val tab = mutableStateOf("timetable")
        val navigator = Navigator()
        val file = TestFile("year.xlsx", syntheticWorkbook(listOf(
            listOf("学 年", "学科・クラス", "月日", "時限", "変更後"),
            listOf("3", "IT", "6/4", "1", "架空科目A"),
        )))
        data.preferences.changeDefaultSchoolYear.value = "2032"
        runBlocking(Dispatchers.Main) { data.refreshInBackground() }
        compose.setContent {
            AppContent(data) {
                val holder = rememberSaveableStateHolder()
                CompositionLocalProvider(LocalNavigator provides navigator, LocalMaterialDocumentPicker provides {}) {
                    holder.SaveableStateProvider(tab.value) { ChangeAnalysisView(model, data.mappings) }
                }
            }
        }
        val field = compose.onNodeWithTag("change-school-year")
        field.performTextReplacement("")
        compose.runOnIdle {
            data.selectDocument(Source.changes, ScopedMaterialSelection(file.uri.toString()), SchoolDataPeriod.current())
        }
        waitUntil("the workbook is analyzed") { !model.state.value.busy && model.state.value.library.changeAnalysis != null }
        assertEquals(2032, model.state.value.library.changeAnalysis?.defaultYear)
        field.performTextReplacement("2032")
        compose.runOnIdle { tab.value = "settings" }
        field.performTextReplacement("2033")
        compose.runOnIdle { tab.value = "timetable" }
        field.assertTextContains("2033")
        compose.onNodeWithTag("material-analyze").performClick()
        waitUntil("the new school year is used") {
            !model.state.value.busy && model.state.value.library.changeAnalysis?.defaultYear == 2033
        }
        assertEquals("2033-06-04", model.state.value.library.changeAnalysis?.records?.single()?.changeDate)
        field.performTextReplacement("")
        compose.runOnIdle { assertEquals(2033, model.automaticChangeSchoolYear) }
        compose.onNodeWithTag("material-analyze").performClick()
        compose.runOnIdle { assertEquals("", data.preferences.changeDefaultSchoolYear.value) }
        waitUntil("the automatic school year is used") {
            !model.state.value.busy && model.state.value.library.changeAnalysis?.defaultYear == model.automaticChangeSchoolYear
        }
    }

    @Test fun workbookCheckWaitsForYearEntryAndResumesOnCommitOrExit() = TestData().use { test ->
        val data = test.data
        val model = data.materials
        val visible = mutableStateOf(true)
        val navigator = Navigator()
        val file = TestFile("draft.xlsx", syntheticWorkbook(listOf(
            listOf("学 年", "学科・クラス", "月日", "時限", "変更後"),
            listOf("3", "IT", "6/4", "1", "架空科目A"),
        )))
        data.preferences.changeDefaultSchoolYear.value = "2032"
        runBlocking(Dispatchers.Main) { data.refreshInBackground() }
        compose.setContent {
            AppContent(data) {
                CompositionLocalProvider(LocalNavigator provides navigator, LocalMaterialDocumentPicker provides {}) {
                    if (visible.value) ChangeAnalysisView(model, data.mappings)
                }
            }
        }
        compose.runOnIdle {
            data.selectDocument(Source.changes, ScopedMaterialSelection(file.uri.toString()), SchoolDataPeriod.current())
        }
        waitUntil("initial selection") { !model.state.value.busy && model.state.value.library.changeAnalysis != null }
        val field = compose.onNodeWithTag("change-school-year")
        fun outcome() = data.fileCheckCenter.state.value.singleFiles[Source.changes]?.outcome(Source.changes)
        for (exit in listOf(false, true)) {
            field.performTextReplacement("203")
            compose.runOnIdle {
                data.fileCheckCenter.check(Source.changes)
                assertEquals(Outcome.WaitingForPrevious, outcome())
                assertEquals(false, model.state.value.busy)
            }
            if (exit) compose.runOnIdle { visible.value = false } else field.performTextReplacement("2033")
            // The test clock removes the screen only when Compose is synchronized.
            compose.waitForIdle()
            waitUntil("deferred check") { !model.state.value.busy && outcome()?.isFinished == true }
            assertEquals(if (exit) Outcome.Unchanged else Outcome.Reanalyzed, outcome())
            val records = model.state.value.library.changeAnalysis?.scheduleRecords
            assertEquals(
                listOf(Triple("2033-06-04", listOf(1), "架空科目A")),
                records?.map { Triple(it.changeDate, it.detailPeriods, it.afterSubject) },
            )
        }
    }

    @Test fun schoolYearFieldShowsTheDraftAndForwardsIncompleteInput() {
        val year = mutableStateOf("2032")
        show {
            val state = ChangeAnalysisState(
                MaterialLibraryState(), status, yearText = year.value, currentSchoolYear = 2032,
                defaultYear = year.value.toIntOrNull()?.takeIf { it in 1900..9998 },
            )
            val actions = ChangeAnalysisActions(setYear = { year.value = it })
            ChangeAnalysisContent(state, actions, FileCheckParts(), ChangePresentation::source) {}
        }
        val field = compose.onNodeWithTag("change-school-year")
        field.assertTextContains("2032")
        compose.runOnIdle { year.value = "2033" }
        field.assertTextContains("2033")
        field.performTextReplacement("203")
        compose.runOnIdle { assertEquals("203", year.value) }
        compose.onNodeWithText(tr("西暦1900〜9998の学校年度を入力してください。")).assertExists()
        reveal(tr("ファイルを選び直す"))
        compose.onNodeWithText(tr("ファイルを選び直す")).assertIsNotEnabled()
    }

    @Test fun partialChangesListTheirPendingTargets() {
        val scope = ChangeUnresolvedTargets.Scope(2032, listOf("1"), ChangeUnresolvedTargets.Scope.Reason.undefinedSchoolYear)
        val pending = ChangeUnresolvedTargets(5, "2032-04-05", "1", scope, emptyList(), original = "架空の記載", readableOriginal = "架空の記載")
        val analysis = ChangeAnalysis(
            sourceDigest = "fictional", sourceName = "架空資料.xlsx", defaultYear = 2032, parsedAt = Instant.EPOCH,
            records = emptyList(), unresolvedTargets = listOf(pending),
        )
        val state = ChangeAnalysisState(MaterialLibraryState(changeAnalysis = analysis), status, currentSchoolYear = 2032, defaultYear = 2032)
        show { ChangeAnalysisContent(state, ChangeAnalysisActions(), FileCheckParts(), ChangePresentation::source) {} }
        // Without a selected file there is nothing to analyze, but the last result stays visible.
        compose.onNodeWithTag("material-analyze").assertIsNotEnabled()
        reveal(tr("確認が残る行"))
        reveal(pending.summary)
        compose.onNodeWithText(pending.summary).assertIsDisplayed()
    }

    @Test fun timetableFailureKeepsThePreviousLessonsAndFilters() {
        fun lesson(name: String, weekday: Int, subject: String) = PDFLesson(name, weekday, 1, TimetableLessonNames(subject), "", 1)
        val analysis = PDFAnalysis(
            kind = MaterialKind.timetable, sourceDigest = "fictional", sourceName = "fictional.pdf", parsedAt = Instant.EPOCH,
            schoolYear = 2032, lessons = listOf(lesson("1_ZZ", 1, "架空科目A"), lesson("2_ZZ", 2, "架空科目B")),
            events = emptyList(), notices = emptyList(),
        )
        val library = MaterialLibraryState(pdfAnalyses = mapOf(MaterialKind.timetable.rawValue to analysis))
        val failure = PDFParseError(PDFParseError.Code.cancelled)
        val opened = mutableListOf<PDFLesson>()
        val state = PDFAnalysisState(library, status, failure = failure, selectedClass = "1_ZZ")
        show { PDFAnalysisContent(state, PDFAnalysisActions(openLesson = { opened += it }), FileCheckParts()) {} }
        revealTag("pdf-failure-message")
        reveal("架空科目A")
        compose.onAllNodesWithText("架空科目B").assertCountEquals(0)
        compose.onNodeWithText("架空科目A").performClick()
        assertEquals(listOf(analysis.lessons.first()), opened)
    }

    @Test fun specialSelectionIsRemovedAfterConfirmation() {
        var removed = 0
        val source = SpecialScheduleSource(SpecialScheduleKind.exam, "fictional.pdf", "fictional", 10, "fictional", Instant.EPOCH)
        val state = SpecialAnalysisState(SpecialScheduleKind.exam, source, null, status, canRemoveSelection = true)
        show { SpecialScheduleAnalysisContent(state, SpecialAnalysisActions(removeSelection = { removed += 1 }), FileCheckParts()) {} }
        revealTag("special-remove-selection")
        compose.onNodeWithTag("special-remove-selection").performClick()
        assertEquals(0, removed)
        compose.onNodeWithTag("special-remove-confirm").performClick()
        assertEquals(1, removed)
    }

    @Test fun specialLessonShowsMissingFields() {
        val lesson = SpecialScheduleLesson("2032-04-05", "1_ZZ", 2, 2, 2, null, listOf("架空科目A"), 1)
        show { SpecialLessonDetail(lesson, "09:00〜09:50", {}) }
        compose.onNodeWithText("架空科目A").assertIsDisplayed()
        compose.onAllNodesWithText(tr("記載なし")).assertCountEquals(2)
        compose.onAllNodesWithText(tr("見出し混入の調査")).assertCountEquals(0)
    }

    @Test fun returnLessonOffersItsPositions() {
        var requests = 0
        val lesson = SpecialScheduleLesson("2032-04-05", "1_ZZ", 2, 2, 2, null, listOf("架空科目A"), 1)
        show { SpecialLessonDetail(lesson, null, {}, ReturnPositionsState(message = "架空の結果"), diagnose = { requests += 1 }) }
        compose.onAllNodesWithText("架空の結果").assertCountEquals(0)
        compose.onAllNodesWithText(tr("位置情報をコピー")).assertCountEquals(0)
        revealTag("return-positions-get")
        compose.onNodeWithTag("return-positions-get").performClick()
        assertEquals(1, requests)
        compose.onAllNodesWithText("架空の結果").assertCountEquals(1)
    }
}
