package jp.n624.takupoke.android.changes

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.espresso.Espresso
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import jp.n624.takupoke.android.home.*
import jp.n624.takupoke.android.shell.*
import jp.n624.takupoke.android.testing.*
import jp.n624.takupoke.android.timetable.*
import jp.n624.takupoke.core.changes.*
import jp.n624.takupoke.core.common.MemoryPreferences
import jp.n624.takupoke.core.common.dateInJapan
import jp.n624.takupoke.core.home.HomeSchedule
import jp.n624.takupoke.core.l10n.AppLanguage
import jp.n624.takupoke.core.l10n.L10n
import jp.n624.takupoke.core.mapping.ChangePresentation
import jp.n624.takupoke.core.materials.*
import jp.n624.takupoke.core.pdf.*
import jp.n624.takupoke.core.personal.PersonalEventsState
import jp.n624.takupoke.core.special.*
import jp.n624.takupoke.core.status.StatusPresentation
import jp.n624.takupoke.core.timetable.TimetablePresentation
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class StoredReviewTest {
    @get:Rule val compose = createComposeRule()
    private val language = L10n.language
    private val app = TestData()
    private val root = TestData.newRoot()
    private var library = MaterialLibrary(root)
    private val record get() = requireNotNull(library.state.record(MaterialKind.changes))
    private val analysis get() = requireNotNull(library.state.changeAnalysis)
    private val day = LocalDate.of(2032, 4, 12)
    private val headers = listOf("学 年", "学科・クラス", "月日", "曜日", "時限", "変更前", "変更後")
    private val settings = TimetableSettings(MemoryPreferences())
    private var page by mutableStateOf("changes")
    private var selected by mutableStateOf("3_IT")
    private lateinit var draft: ChangeEditorDraft
    private val scope = "2032年度の対象定義なし（学 年 3）"
    private val warning = "時間割変更の対象を確認中です。$scope。"

    @After fun close() {
        app.close()
        root.deleteRecursively()
        L10n.language = language
    }

    private fun row(period: Int, subject: String, grade: Int = 3, target: String = "IT") =
        listOf("$grade", target, "$day", "月", "$period", "", subject)

    private fun acquire(rows: List<List<String>>) {
        L10n.language = AppLanguage.JAPANESE
        val bytes = syntheticWorkbook(listOf(headers) + rows)
        val file = library.newStagingURL().apply { writeBytes(bytes) }
        val digest = file.inputStream().use { MaterialFileReader.copy(it, null, isWorkbook = true, check = {}).digest }
        library.commit(file, MaterialKind.changes, MaterialSource(), "sample.xlsx", bytes.size, digest,
            modifiedAt = null, reuseUnchanged = true)
    }

    private fun save(view: ChangeWorkbookReview, edits: Map<Int, ChangeRowEdit>) {
        library.saveChangeEditor(view, 2032, record.selectionIdentity, record.digest, edits, manual = true)
        library = MaterialLibrary(root)
    }

    private fun show() {
        compose.setContent {
            AppContent(app.data) {
                CompositionLocalProvider(LocalNavigator provides remember { Navigator() }) {
                    val legacy = page == "legacy" || page == "pdf"
                    val pdf = PDFAnalysis(version = if (page == "pdf") 2 else PDFAnalysis.parserVersion - if (legacy) 1 else 0,
                        kind = MaterialKind.timetable, sourceDigest = "sample", sourceName = "sample.pdf",
                        parsedAt = Instant.EPOCH, schoolYear = 2032, term = if (legacy) null else "前期",
                        lessons = listOf(PDFLesson("3_IT", 1, 1, TimetableLessonNames("架空通常"), "", 1)),
                        events = emptyList(), notices = emptyList())
                    val source = MaterialRecord(MaterialKind.timetable, MaterialSource(), pdf.sourceName, "saved.pdf",
                        100, pdf.sourceDigest, acquiredAt = pdf.parsedAt)
                    val state = library.state.copy(records = library.state.records + source,
                        pdfAnalyses = mapOf(MaterialKind.timetable.rawValue to pdf))
                    val sources = TimetableSources(state, SourceLoad(ready = true))
                    val status = StatusPresentation.network(null)
                    when (page) {
                        "editor" -> ChangeWorkbookEditorView(draft, ChangeEditorStatus(analysis = state.changeAnalysis),
                            ChangeEditorActions(save = { view, edits ->
                                save(view, edits)
                                page = "changes"
                                null
                            }, dismiss = { page = "changes" }), ChangePresentation::source)
                        "changes" -> ChangeAnalysisContent(ChangeAnalysisState(state, status, currentSchoolYear = 2032,
                            defaultYear = 2032, selectedClass = selected), ChangeAnalysisActions(openEditor = ::editStoredFile), FileCheckParts(),
                            ChangePresentation::source) {}
                        "pdf" -> PDFAnalysisContent(PDFAnalysisState(state, status, hasSelectedPDF = true, hasAnalysisPDF = true), PDFAnalysisActions(), FileCheckParts()) {}
                        "week" -> TimetableScreen(sources, settings, PersonalEventsState(), WeekActions(), { day },
                            remember { TimetableScreenState(day) })
                        else -> Column(Modifier.verticalScroll(rememberScrollState())) {
                            val home = HomeSchedule(TimetablePresentation(sources.schedule(true), null), day, listOf(selected), false)
                            HomeTodayView(HomeTodayState(home, day.dateInJapan(8)!!, ScheduleLoadState.ready,
                                sources.specials.copy(ready = true), true, true), HomeTodayActions({}, {}, {}, {}, {}, {})) {}
                        }
                    }
                }
            }
        }
    }

    private fun editStoredFile() {
        val review = library.changeEditor(2032)
        draft = ChangeEditorDraft(ChangePreview("sample.xlsx", 2032, emptyList(), emptyList(), editor = review), review)
        page = "editor"
    }

    private fun open() {
        click("change-open-editor")
        verified()
    }

    private fun verified() = compose.waitUntil(10_000) { draft.isVerified }
    private fun tag(id: String) = compose.onNodeWithTag(id)
    private fun reveal(matcher: SemanticsMatcher, list: String = "detail-list"): SemanticsNodeInteraction {
        tag(list).performScrollToNode(matcher)
        return compose.onNode(matcher).assertIsDisplayed()
    }
    private fun click(id: String) = reveal(hasTestTag(id)).performClick()
    private fun applyChanges() {
        verified()
        tag("change-apply").assertIsEnabled().performClick()
        tag("change-apply-confirm").performClick()
        compose.waitForIdle()
        assertEquals("changes", page)
    }

    private fun lessons(vararg expected: String) {
        assertEquals(expected.sorted(), analysis.records.map {
            assertEquals(day.toString(), it.changeDate)
            "${it.className} ${it.period} ${it.afterSubject}"
        }.sorted())
    }

    private fun homeLessons(vararg names: String) {
        val lesson = hasTestTag("home-lesson-row")
        compose.onAllNodes(lesson).assertCountEquals(names.size)
        names.forEachIndexed { index, name ->
            compose.onAllNodes(lesson)[index].assert(hasContentDescription("科目、$name、", substring = true))
        }
    }

    @Test fun scopeReviewAndCorrectionUseTheStoredWorkbook() {
        acquire(listOf(row(1, "架空前回A")))
        library.reanalyzeChanges(2032)
        val parsedAt = DateTimeFormatter.ofPattern("yyyy年M月d日 HH:mm", Locale.ROOT)
            .withZone(ZoneOffset.ofHours(9)).format(analysis.parsedAt)
        acquire(listOf(row(2, "架空確定D"), row(3, "架空別E", 4), row(1, "架空解決C", target = "全")))
        library.reanalyzeChanges(2032)
        val identity = record.selectionIdentity
        val digest = record.digest
        library = MaterialLibrary(root)
        lessons("3_IT 2 架空確定D", "4_IT 3 架空別E")
        assertEquals(listOf(4), analysis.pendingTargets.map { it.sourceRow })
        assertEquals(listOf("架空前回A"), analysis.retainedRecords.flatMap { it.records }.map { it.afterSubject })
        show()
        reveal(hasText("確定済みの件数"))
        compose.onNodeWithText("2件").assertExists()
        reveal(hasText("確認が残る行"))
        compose.onNodeWithText("1行").assertExists()
        reveal(hasText("4行目の「全」・$scope")).performClick()
        reveal(hasText("架空解決C", substring = true))
        page = "home"
        tag("home-change-pending-targets").assert(hasText(warning))
        homeLessons("架空前回A", "架空確定D")
        compose.onAllNodesWithTag("home-lesson-row")[0].assert(hasContentDescription("前回結果", substring = true))
        selected = "4_IT"
        tag("home-change-pending-targets").assertDoesNotExist()
        homeLessons("架空別E")
        selected = "3_IT"
        settings.selectedClasses.value = selected
        page = "week"
        compose.scrollList("timetable-list", hasTestTag("timetable-week-grid"))
        tag("timetable-card-$day-1").assert(hasContentDescription("前回結果", substring = true))
        tag("timetable-card-$day-2").assert(hasContentDescription("架空確定D", substring = true))
        for (period in 3..8) tag("timetable-card-$day-$period").assertDoesNotExist()

        tag("timetable-card-$day-1").performClick()
        compose.onNode(hasText("前回結果の解析日時") and hasText(parsedAt)).performScrollTo().assertIsDisplayed()
        tag("timetable-detail-close").performClick()
        reveal(hasTestTag("timetable-week-notice-disclosure"), "timetable-list").performClick()
        val notice = hasTestTag("week-change-pending-targets")
        reveal(notice, "timetable-list").assert(hasAnyDescendant(hasText(warning)))
            .assert(hasAnyDescendant(hasText("4月12日（3-IT）")))
        reveal(hasTestTag("change-list-pending-targets"), "timetable-list").assert(hasText(warning))
        reveal(hasText("前回結果・対象クラス確認待ち"), "timetable-list").assert(hasText("架空前回A", substring = true))
        page = "changes"
        open()
        reveal(hasText("確認できた範囲は反映済みです。"))
        tag("change-pending-row-count").assertTextEquals("あと1行の確認が必要です。")
        assertEquals(setOf(4), draft.pending)
        click("change-group-unknownAll-1-4")
        click("change-editor-row-4")
        reveal(hasText("学科・クラス　「全」の一部または全部を確認してください。$scope。"), "change-editor-form-4")
        repeat(2) { Espresso.pressBack() }
        tag("change-apply").performClick()
        compose.onNodeWithText("確認できた範囲を時間割に反映します。1行に対象クラスの確認が残ります。").assertIsDisplayed()
        compose.onNodeWithText("キャンセル").performClick()
        reveal(hasText("時間割のプレビュー")).performClick()
        val pending = "change-preview-pending-targets"
        compose.await(hasTestTag(pending))
        tag(pending).assert(hasText(warning))
        for ((name, subject) in listOf("3-IT" to "架空確定D", "4-IT" to "架空別E")) {
            click("change-preview-class")
            compose.onNode(hasText(name) and hasAnyAncestor(isPopup())).performScrollTo().performClick()
            if (name == "3-IT") tag(pending).assert(hasText(warning)) else tag(pending).assertDoesNotExist()
            reveal(hasText(subject))
            compose.onNodeWithText("架空前回A").assertDoesNotExist()
            compose.onNodeWithText("架空解決C").assertDoesNotExist()
        }
        Espresso.pressBack()
        assertEquals(setOf(4), draft.pending)
        click("change-group-unknownAll-1-4")
        click("change-editor-row-4")
        reveal(hasTestTag("change-editor-field-1"), "change-editor-form-4").performTextReplacement("IT")
        Espresso.closeSoftKeyboard()
        verified()
        repeat(2) { Espresso.pressBack() }
        applyChanges()
        assertEquals(identity, record.selectionIdentity)
        assertEquals(digest, record.digest)
        assertTrue(analysis.pendingTargets.isEmpty() && analysis.retainedRecords.isEmpty())
        lessons("3_IT 1 架空解決C", "3_IT 2 架空確定D", "4_IT 3 架空別E")
        page = "home"
        tag("home-change-pending-targets").assertDoesNotExist()
        homeLessons("架空解決C", "架空確定D")
        compose.onNode(hasContentDescription("前回結果", substring = true)).assertDoesNotExist()
        page = "week"
        compose.scrollList("timetable-list", hasTestTag("timetable-week-grid"))
        tag("timetable-card-$day-1").assert(hasContentDescription("架空解決C", substring = true))
        tag("timetable-card-$day-2").assert(hasContentDescription("架空確定D", substring = true))
        for (period in 3..8) tag("timetable-card-$day-$period").assertDoesNotExist()
    }

    @Test fun olderResultsAndUnavailableSelectionsKeepTheirWarnings() {
        acquire(listOf(row(2, "架空確定D")))
        library.reanalyzeChanges(2032)
        page = "legacy"
        show()
        compose.onNodeWithText("通常時間割の学期を確認できません。元PDFを再解析してください。").performScrollTo().assertIsDisplayed()
        selected = "1_IT"
        settings.selectedClasses.value = selected
        page = "home"
        compose.onNodeWithText("このクラスの通常時間割がありません。").performScrollTo().assertIsDisplayed()
        page = "week"
        val missing = "保存したクラスの一部は現在の資料にありません。選択は保持しています。"
        compose.scrollList("timetable-list", hasText(missing))
        compose.onNodeWithText(missing).assertIsDisplayed()
        tag("timetable-class-selection").assert(hasText("1-IT"))
        page = "changes"
        reveal(hasText("選択したクラスは現在の解析結果にありません。選択は保持しています。"))
        assertEquals("1_IT", settings.selectedClasses.value)
        page = "pdf"
        reveal(hasText("旧版の解析結果には文字順の誤りが含まれる場合があります。保存済みPDFを再解析してください。"))
    }

    @Test fun onlyAmbiguousWeekdaysRequireANewDecision() {
        fun weekdays(count: Int, value: String) = List(count) { listOf("", "", "", value, "", "", "") }
        val first = listOf(row(1, "架空科目A"))
        val excluded = (3..92).associateWith { ChangeRowEdit(excluded = true) }
        acquire(first + weekdays(46, "火") + weekdays(44, "日"))
        save(library.changeEditor(2032), excluded)
        lessons("3_IT 1 架空科目A")
        acquire(first + weekdays(45, "火") + weekdays(45, "日") + listOf(row(2, "架空科目B")))
        show()
        val group = "change-group-weekdayOnly-3-48"
        open()
        assertEquals((3..47).toSet(), draft.edits.keys)
        assertEquals((48..92).toSet(), draft.view.conflicts)
        tag("change-apply").assertIsNotEnabled()
        click(group)
        click("change-select-row-49")
        click("change-confirm-carryover-exclusion")
        verified()
        assertEquals((48..92).toSet() - 49, draft.pending)
        assertEquals(excluded[49], draft.edits[49])
        Espresso.pressBack()
        compose.waitForIdle()
        assertEquals("changes", page)
        open()
        assertEquals((48..92).toSet(), draft.pending)
        click(group)
        click("change-select-all")
        click("change-confirm-carryover-exclusion")
        verified()
        assertTrue(draft.pending.isEmpty())
        assertEquals(excluded, draft.edits)
        reveal(hasTestTag("change-edited-rows")).assert(hasText("修正済み（90行）"))
        tag("change-apply").performClick()
        compose.onNodeWithText("除外する行：3〜92行目").assertIsDisplayed()
        compose.onNodeWithText("キャンセル").performClick()
        assertEquals(excluded, draft.edits)
        applyChanges()
        reveal(hasTestTag("change-skipped-count")).assertTextEquals("90行を除外して読み込んでいます。更新後も元の行の内容が同じ場合は引き継ぎます。")
        val saved = library.changeEditor(2032)
        assertEquals(excluded, saved.edits)
        assertTrue(saved.conflicts.isEmpty())
        lessons("3_IT 1 架空科目A", "3_IT 2 架空科目B")
    }
}
