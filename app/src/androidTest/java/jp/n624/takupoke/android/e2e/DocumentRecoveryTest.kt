package jp.n624.takupoke.android.e2e

import androidx.compose.ui.test.*
import androidx.test.espresso.Espresso
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import jp.n624.takupoke.android.recovery.usePDFRecovery
import jp.n624.takupoke.android.testing.*
import jp.n624.takupoke.core.changes.ChangeParseError
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.common.schoolYear
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.materials.*
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.recovery.RecoveryConversion
import jp.n624.takupoke.core.special.SpecialScheduleKind
import org.junit.Assert.*
import org.junit.Test

class DocumentRecoveryTest : ScreenFlow() {
    private val materials get() = data.materials.state.value
    private val specials get() = data.specialSchedules.state.value
    private val ordinary get() = File(root, "SchoolMaterials")
    private val exams get() = File(root, "SpecialSchedules")
    private val failure = PDFParseError(
        PDFParseError.Code.unsupported, page = 1, stage = PDFParseError.Stage.vectorObjects, branch = PDFParseError.Branch.b126,
    )
    private val unreadable get() = tr("端末内の保存情報を読み取れません。既存データを保護するため更新を停止しました。")
    private val problem = AcquisitionProblem.permission
    private val pdf get() = syntheticPdf(SyntheticPage(600.0, 800.0).apply { write("架空資料", 50.0, 50.0) })
    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun files() {
        compose.tap("tab-settings")
        tap("時間割ファイル")
        compose.await("material-row-timetable")
    }

    private fun detail(id: String) {
        compose.tap("material-row-$id")
        compose.await("detail-list")
    }

    private fun reveal(matcher: SemanticsMatcher) {
        compose.onNodeWithTag("detail-list").performScrollToNode(matcher)
        compose.onAllNodes(matcher).onFirst().assertIsDisplayed()
    }

    private fun diagnostic() {
        reveal(hasTestTag("pdf-failure-message") and hasText(failure.userMessage))
        reveal(hasTestTag("pdf-failure-code") and hasText(tr("%@（%lldページ目）", "P12 / R126", 1)))
        compose.onNodeWithText(problem.message).assertDoesNotExist()
    }

    private fun SpecialScheduleStore.install(kind: SpecialScheduleKind, bytes: ByteArray = pdf) {
        saveSelection(newStagingURL().apply { writeBytes(bytes) }, kind, "sample.pdf", bytes.size, digest(bytes))
    }

    private fun MaterialLibrary.install(kind: MaterialKind, bytes: ByteArray) {
        commit(newStagingURL().apply { writeBytes(bytes) }, kind, MaterialSource(), "sample.${kind.fileExtension}", bytes.size, digest(bytes), null)
    }

    private fun previous(title: String, parse: Boolean) = tr(
        "%@適用できる範囲には保存済みの正常な解析結果を表示しています。",
        tr(if (parse) "%@の資料を解析できませんでした。" else "%@の資料を取得できませんでした。", tr(title)),
    )

    @Test fun firstFailuresExplainReselectionAndOpenBothExamDetails() {
        SampleData.fill(test, documents = false)
        reopen()
        MaterialLibrary(ordinary).recordFailure(MaterialKind.timetable, problem.diagnosticMessage, problem = problem)
        val store = SpecialScheduleStore(exams)
        for (kind in SpecialScheduleKind.entries) {
            store.install(kind)
            store.recordFailure(failure, kind)
        }
        launch()
        val guidance = tr("%@を取得できませんでした。ファイルを選び直してください。", tr("通常時間割"))
        visible(guidance)
        fun message(kind: SpecialScheduleKind) =
            tr("%@正常な解析結果がありません。", tr("%@の資料を解析できませんでした。", kind.title))
        SpecialScheduleKind.entries.forEach { visible(message(it)) }
        compose.tap("tab-timetable")
        for (kind in SpecialScheduleKind.entries) {
            // Returning from a document recreates the week with its warnings collapsed.
            compose.tap("timetable-week-notice-disclosure")
            compose.await(shows(message(kind)))
            compose.tap(shows(tr("%@の資料を確認", kind.title)))
            compose.await("detail-list")
            diagnostic()
            compose.onNodeWithTag("material-analyze").assertIsEnabled()
            reveal(hasTestTag("material-show-pdf") and isEnabled())
            back()
        }
        files()
        compose.onNodeWithTag("material-row-timetable").performScrollTo().assertIsEnabled()
            .assertContentDescriptionEquals(tr("%@のファイルを選ぶ", tr("通常時間割")))
            .assert(hasStateDescription(listOf(tr("取得できませんでした"), problem.message).joinToString(tr("、"))))
        assertTrue(specials.records.isEmpty())
        reopen()
        launch()
        visible(guidance)
        SpecialScheduleKind.entries.forEach { visible(message(it)) }
        assertTrue(specials.records.isEmpty())
    }

    @Test fun parseAndAcquisitionDiagnosticsStayWithTheirOwnDocuments() {
        SampleData.fill(test, documents = false)
        reopen()
        MaterialLibrary(ordinary).apply {
            install(MaterialKind.timetable, pdf)
            recordPDFFailure(failure, MaterialKind.timetable)
            install(MaterialKind.changes, byteArrayOf(1, 2))
            recordParseFailure(ChangeParseError(ChangeParseError.Code.invalidArchive), SampleData.today.schoolYear)
        }
        val store = SpecialScheduleStore(exams)
        for (kind in SpecialScheduleKind.entries) {
            val bytes = if (kind == SpecialScheduleKind.exam) SampleData.examPdf() else SampleData.returnPdf()
            store.install(kind, bytes)
            val source = store.sources.getValue(kind)
            val file = checkNotNull(store.selectedURL(kind))
            store.saveAnalysis(data.files.analyzer.special(file, kind, source.digest, source.originalName) {})
            store.recordAcquisitionFailure(kind, MaterialError(MaterialError.Code.accessExpired))
        }
        launch()
        files()
        detail("timetable")
        diagnostic()
        back()
        detail("changes")
        reveal(hasText(tr("XLSXの構造を読み取れません。破損・暗号化されたファイルは解析できません。")))
        compose.onNodeWithTag("change-school-year").performTextReplacement("1899")
        Espresso.closeSoftKeyboard()
        reveal(hasText(tr("西暦1900〜9998の学校年度を入力してください。")))
        compose.onNodeWithTag("material-analyze").assertIsNotEnabled()
        compose.onNodeWithTag("change-school-year").performTextReplacement(SampleData.today.schoolYear.toString())
        Espresso.closeSoftKeyboard()
        back()
        for (kind in SpecialScheduleKind.entries) {
            detail(kind.name)
            reveal(hasText(problem.message))
            compose.onNodeWithTag("pdf-failure-code").assertDoesNotExist()
            reveal(hasText(tr("ファイルの自動更新確認には、このPDFをもう一度選んでください。")))
            reveal(hasTestTag("special-remove-selection"))
            compose.tap("special-remove-selection")
            compose.await(hasText(tr("%@の選択を解除しますか？", kind.title)))
            compose.onNodeWithTag("special-remove-confirm").assertIsEnabled()
            compose.onNodeWithText(tr("端末に保存したこの資料のPDF、解析結果、訂正内容、関連する通知が削除されます。復旧時の退避コピーも、この資料と特定して個別に削除できるものは削除します。OneDriveなどの元ファイルは残ります。")).assertExists()
            tap("キャンセル")
            assertEquals(SpecialScheduleKind.entries.toSet(), specials.sources.keys)
            back()
        }
    }

    @Test fun savedResultsRemainUsableAndOnlyFailingFilesShowWarnings() {
        SampleData.fill(test)
        val before = materials.library
        val saved = specials.records
        reopen()
        MaterialLibrary(ordinary).apply {
            // A working grant would refresh the workbook and clear the failure on foreground entry.
            val record = checkNotNull(state.record(MaterialKind.changes))
            persist(state.replacing(record.copy(source = record.source.copy(grant = null))))
            recordFailure(MaterialKind.changes, problem.diagnosticMessage, problem = problem)
        }
        SpecialScheduleStore(exams).apply {
            install(SpecialScheduleKind.exam)
            recordFailure(failure, SpecialScheduleKind.exam)
        }
        launch()
        visible(previous("時間割変更", false))
        visible(previous("試験時間割", true))
        compose.await(shows("架空代替科目"))
        files()
        detail("timetable")
        reveal(hasText(tr("解析済み")))
        compose.onNodeWithText(problem.message).assertDoesNotExist()
        back()
        detail("changes")
        reveal(hasText(problem.message))
        reveal(hasTestTag("material-analysis-section"))
        back()
        detail("exam")
        diagnostic()
        reveal(hasText(tr("前回の解析結果です。現在のファイルを解析してください。")))
        reveal(hasText(tr("%lld件", 16)))
        assertEquals(before.pdfAnalyses, materials.library.pdfAnalyses)
        assertEquals(before.changeAnalysis, materials.library.changeAnalysis)
        assertEquals(saved, specials.records)
    }

    @Test fun partialRecoveryPreservesDamagedBytesAndHealthyExam() {
        SampleData.fill(test)
        val healthy = specials.records.getValue(SpecialScheduleKind.exam)
        reopen()
        val damaged = "broken".encodeToByteArray()
        File(exams, "examReturn.json").writeBytes(damaged)
        launch()
        files()
        visible(tr("使える資料を復旧しました。読み取れなかった保存データは端末内に保全しています。"))
        compose.onNodeWithTag("material-row-examReturn").performScrollTo().assertIsEnabled()
            .assertContentDescriptionEquals(tr("%@のファイルを選ぶ", SpecialScheduleKind.examReturn.title))
        detail("exam")
        reveal(hasText(tr("%lld件", 16)))
        assertEquals(setOf(SpecialScheduleKind.exam), specials.records.keys)
        assertEquals(healthy.analysis, specials.records.getValue(SpecialScheduleKind.exam).analysis)
        assertArrayEquals(damaged, File(exams, "damaged/examReturn.json").readBytes())
    }

    @Test fun unreadableLibraryDoesNotOfferAnEmptySelection() {
        SampleData.fill(test)
        val before = materials.library.pdfAnalyses
        reopen()
        val marker = File(ordinary, "library.json")
        val bytes = marker.readBytes()
        marker.writeText("broken")
        launch()
        visible(tr("データを読み込めませんでした。"))
        tap("再試行")
        waitUntil("read fails again") { materials.failed && !materials.busy }
        visible(tr("データを読み込めませんでした。"))
        compose.tap("tab-timetable")
        compose.await("timetable-retry")
        compose.onNodeWithTag("timetable-retry").assertIsEnabled()
        files()
        for (name in listOf("timetable", "changes")) compose.onNodeWithTag("material-row-$name").assertIsNotEnabled()
        marker.writeBytes(bytes)
        tap("保存情報を再読み込み")
        waitUntil("saved library restored") { materials.ready && !materials.busy }
        compose.onNodeWithText(tr("保存情報を再読み込み")).assertDoesNotExist()
        assertEquals(before, materials.library.pdfAnalyses)
        detail("timetable")
        reveal(hasTestTag("material-analysis-section"))
    }

    @Test fun auxiliaryReadFailuresKeepLessonsUntilBothStoresRecover() {
        SampleData.fill(test)
        val original = materials.library
        val results = specials.records
        reopen()
        val folders = listOf(exams, File(root, "SchoolEventsAPI"))
        folders.forEach { folder ->
            check(folder.renameTo(File(root, folder.name + "-saved")))
            folder.writeText("blocked")
        }
        launch()
        val warnings = listOf(
            tr("試験・返却資料を確認できないため、通常の時間割を表示しています。"),
            tr("学校行事を確認できないため、通常の時間割を表示しています。"),
        )
        warnings.forEach(::visible)
        tap("試験・返却資料を再読み込み")
        tap("学校行事を再読み込み")
        warnings.forEach(::visible)
        compose.onNodeWithText(tr("学校行事は未取得です。")).assertDoesNotExist()
        compose.tap(hasTestTag("home-lesson-row") and shows("架空実習3"))
        compose.await("timetable-detail")
        compose.tap("timetable-detail-close")
        compose.tap("tab-timetable")
        compose.tap("timetable-week-notice-disclosure")
        warnings.forEach { compose.await(shows(it)) }
        compose.scrollList("timetable-list", hasTestTag("timetable-week-grid"))
        compose.await("timetable-card-${SampleData.monday}-1")
        files()
        compose.onNodeWithText(tr("保存情報を再読み込み")).performScrollTo().assertIsEnabled()
        folders.forEach { folder ->
            check(folder.delete())
            check(File(root, folder.name + "-saved").renameTo(folder))
        }
        reopen()
        launch()
        compose.await(shows("架空実習3"))
        waitUntil("both auxiliary files reopen") { specials.ready && data.schoolEvents.saved.containsKey(SampleData.today.schoolYear) }
        warnings.forEach { compose.onNodeWithText(it).assertDoesNotExist() }
        assertEquals(results.mapValues { it.value.analysis }, specials.records.mapValues { it.value.analysis })
        assertEquals(original.pdfAnalyses, materials.library.pdfAnalyses)
        compose.tap("tab-timetable")
        warnings.forEach { compose.onNodeWithText(it).assertDoesNotExist() }
        compose.await("timetable-card-${SampleData.monday}-1")
    }

    // The recovery reader needs printed weekday headings as well as period numbers.
    private fun recoveryTimetable(): ByteArray {
        val period = SchoolDataPeriod.current()
        val term = if (period.half == 1) "前期" else "後期"
        val page = SyntheticPage(1750.0, 1000.0)
        fun write(text: String, x: Double, y: Double) = page.write(text, x, y, 3.0, 4.0)
        write("令和${period.schoolYear - 2018}年度 ${term}時間割", 20.0, 15.0)
        "月火水木金".forEachIndexed { index, day -> write(day.toString(), 255.0 + index * 320, 48.0) }
        for (index in 0 until 40) write("${index % 8 + 1}", 118.0 + index * 40, 68.0)
        for (y in listOf(60.0, 80.0, 215.0)) page.horizontal(y, 0.0, 1700.0)
        for (x in listOf(0.0, 60.0)) page.vertical(x, 60.0, 215.0)
        for (index in 0..40) page.vertical(100.0 + index * 40, 60.0, 215.0)
        write("1", 28.0, 145.5)
        for (index in 0..2) {
            write("${index + 1}", 76.0, 100.0 + index * 45)
            if (index < 2) page.horizontal(125.0 + index * 45, 60.0, 1700.0)
        }
        write("架空候補", 422.0, 88.0)
        write("架空教員乙", 422.0, 99.0)
        write("架空室丙", 422.0, 110.0)
        return syntheticPdf(page)
    }

    @Test fun replacingTheReviewedPdfCannotOverwriteThePreviousResult() {
        SampleData.fill(test)
        val original = materials.library.pdfAnalyses
        reopen()
        val kind = MaterialKind.timetable
        val input = recoveryTimetable()
        MaterialLibrary(ordinary).apply {
            install(kind, input)
            recordPDFFailure(PDFParseError(PDFParseError.Code.unsupported, page = 1), kind)
        }
        onMain { data.preferences.usePDFRecovery.value = true }
        launch()
        files()
        detail("timetable")
        reveal(hasText(tr("端末内で復旧する")))
        tap("端末内で復旧する")
        val local = checkNotNull(materials.pdfURLs[kind])
        local.writeBytes(pdf)
        tap("端末内で復旧を開始")
        waitUntil("modified original rejected") { data.recovery.state.value.failure != null }
        visible(tr("端末に保存された元のPDFを確認できませんでした。資料の解析画面で状態を確認してください。"))
        compose.onNodeWithText(tr("この資料全体の結果を使用")).assertDoesNotExist()
        assertEquals(original, materials.library.pdfAnalyses)
        local.writeBytes(input)
        compose.tap(hasContentDescription(tr("閉じる")))
        reveal(hasText(tr("端末内で復旧する")))
        tap("端末内で復旧する")
        tap("端末内で復旧を開始")
        val adopt = tr("この資料全体の結果を使用")
        compose.await(hasText(adopt))
        val preview = checkNotNull(data.recovery.state.value.preview)
        assertEquals(digest(input), preview.source.digest)
        assertEquals(120, preview.document.requiredSlots.size)
        assertEquals(preview.document.requiredSlots.toSet(), preview.document.cells.flatMap { it.slots }.toSet())
        val lesson = RecoveryConversion.timetable(preview).lessons.single()
        assertEquals("1_1", lesson.className)
        assertEquals(2, lesson.weekday)
        assertEquals(1, lesson.period)
        assertEquals("架空候補", lesson.names.subject)
        assertEquals("架空教員乙", lesson.names.teacher)
        assertEquals("架空室丙", lesson.names.room)
        local.writeBytes(pdf)
        tap("この資料全体の結果を使用")
        visible(tr("資料の選択や保存状態が変わったため採用できませんでした。元のPDFから再試行してください。"))
        compose.onNodeWithText(adopt).assertDoesNotExist()
        assertEquals(original, materials.library.pdfAnalyses)
        assertEquals(original, MaterialLibrary(ordinary).state.pdfAnalyses)

        local.writeBytes(input)
        tap("復旧を最初からやり直す")
        tap("この資料全体の結果を使用")
        visible(tr("復旧結果を採用しました。"))
        val saved = materials.library.pdfAnalyses.getValue(kind.rawValue)
        assertEquals(digest(input), saved.sourceDigest)
        assertEquals(120, checkNotNull(saved.recovery).document.requiredSlots.size)
        assertEquals(listOf(lesson), saved.lessons)
        assertEquals(saved, MaterialLibrary(ordinary).state.pdfAnalyses.getValue(kind.rawValue))
    }

    private fun pauseChecks() {
        onMain {
            data.materials.pauseAutomaticChecks()
            data.specialSchedules.pauseAutomaticChecks()
        }
        waitUntil("file models idle") { !materials.busy && !specials.busy }
    }

    private fun blockWrites(block: () -> Unit) {
        check(ordinary.setWritable(false, false))
        try {
            block()
        } finally {
            check(ordinary.setWritable(true, true))
        }
    }

    @Test fun cancellingThenFailingAFileSaveKeepsTheOriginalUntilSuccess() {
        SampleData.fill(test, documents = false)
        launch()
        files()
        val file = TestFile("regular.pdf", SampleData.timetablePdf())
        assertEquals(1, answeringFileChooser(file) {
            compose.tap("material-row-timetable")
            waitUntil("regular file") { !materials.busy && materials.library.pdfAnalyses.isNotEmpty() }
        })
        pauseChecks()
        val old = materials.library.pdfAnalyses
        val release = CountDownLatch(1)
        val entered = CountDownLatch(1)
        data.materials.ownerQueue.async {
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
        }
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            compose.tap("files-check-selected")
            compose.await("files-cancel")
            compose.onNodeWithTag("files-check-selected").assertIsNotEnabled()
            compose.tap("files-cancel")
            compose.onNodeWithTag("material-row-timetable").assertIsEnabled()
        } finally {
            release.countDown()
        }
        waitUntil("cancelled") { !materials.busy && data.fileCheckCenter.state.value.selectedFiles?.isFinished == true }
        val cancelled = tr("更新確認を中止しました。%1\$lld/%2\$lldファイルの確認が完了しています。", 0, 1)
        compose.onNodeWithTag("file-check-result").assert(hasAnyDescendant(hasText(cancelled)))
        assertEquals(old, materials.library.pdfAnalyses)
        file.write(SampleData.timetablePdf("架空改訂"))
        detail("timetable")
        fun update() {
            reveal(hasTestTag("file-check-single"))
            compose.await(hasTestTag("file-check-single") and isEnabled())
            compose.tap("file-check-single")
        }
        blockWrites {
            update()
            waitUntil("commit failed") { materials.failed && !materials.busy }
            assertEquals(old, materials.library.pdfAnalyses)
        }
        val error = materials.message
        update()
        waitUntil("new timetable") { !materials.busy && materials.library.pdfAnalyses != old }
        compose.tap("tab-home")
        compose.await(shows("架空改訂C"))
        compose.onAllNodes(shows("架空科目C")).assertCountEquals(0)
        assertEquals(unreadable, error)
    }

    private fun editor() {
        reveal(hasTestTag("change-open-editor"))
        compose.tap(hasTestTag("change-open-editor") and isEnabled())
        compose.await("change-apply")
    }

    private fun editControl(tag: String): SemanticsNodeInteraction {
        val dialog = hasAnyAncestor(isDialog())
        compose.onNode(hasTestTag("detail-list") and dialog).performScrollToNode(hasTestTag(tag))
        return compose.onNode(hasTestTag(tag) and dialog)
    }

    private fun applyEdits() {
        compose.await(hasTestTag("change-apply") and isEnabled())
        compose.tap("change-apply")
        compose.tap("change-apply-confirm")
    }

    @Test fun selectedGroupsRequireConfirmationAndReopenWithTheSavedRows() {
        SampleData.fill(test, documents = false)
        val day = SampleData.monday
        fun row(grade: String, period: Int) = SampleData.changeRow(grade, "CN", day, period, "変更", "架空科目$period")
        val rows = MutableList(300) { emptyList<String>() }
        rows[0] = SampleData.changeHeaders
        rows[1] = row("2", 1)
        rows[2] = row("2", 2).toMutableList().apply { set(3, "火") }
        rows[3] = listOf("", "", "", "火")
        rows[5] = row("", 5)
        rows[6] = row("", 6)
        for (i in 199..299) rows[i] = listOf("", "", "", "土")
        launch()
        files()
        val file = TestFile("groups.xlsx", syntheticWorkbook(rows))
        assertEquals(1, answeringFileChooser(file) {
            compose.tap("material-row-changes")
            waitUntil("workbook saved") { materials.record(MaterialKind.changes) != null && !materials.busy }
        })
        detail("changes")
        editor()
        val apply = compose.onNodeWithTag("change-apply")
        apply.assertIsNotEnabled()
        fun select(group: String, selection: String) {
            editControl("change-group-$group").performClick()
            val option = "change-select-$selection"
            editControl(option)
            compose.await(hasTestTag(option) and isEnabled())
            compose.onNodeWithTag(option).assertIsOff().performClick().assertIsOn()
        }
        val exclusions = listOf("weekdayMismatch-3-3" to "row-3", "weekdayOnly-3-4" to "row-4", "weekdayOnly-3-200" to "all")
        for ((index, pair) in exclusions.withIndex()) {
            val (group, selection) = pair
            compose.await(hasTestTag("change-pending-row-count") and hasText(tr("あと%lld行の確認が必要です。", 105 - index)))
            select(group, selection)
            editControl("change-exclude-selected").performClick()
            apply.assertIsNotEnabled()
        }
        for ((number, grade) in listOf(6 to "1", 7 to "2")) {
            compose.await(hasTestTag("change-pending-row-count") and hasText(tr("あと%lld行の確認が必要です。", 8 - number)))
            select("year-0-$number", "row-$number")
            editControl("change-group-value").performTextReplacement(grade)
            Espresso.closeSoftKeyboard()
            editControl("change-enter-selected").assertIsEnabled().performClick()
        }
        compose.await(hasTestTag("change-apply") and isEnabled())
        apply.performClick()
        val ranges = listOf(3 to 4, 200 to 300).joinToString(tr("、")) { (a, b) -> tr("%lld〜%lld行目", a, b) }
        compose.await(hasText(tr("除外する行：%@", ranges)))
        tap("キャンセル")
        assertNull(materials.library.changeAnalysis)
        applyEdits()
        waitUntil("edits saved") { !materials.busy && materials.changePreview == null }
        fun verify() {
            reveal(hasTestTag("change-skipped-count") and hasText(tr("%lld行を除外して読み込んでいます。更新後も元の行の内容が同じ場合は引き継ぎます。", 103)))
            reveal(hasTestTag("change-skipped-rows") and hasText(tr("除外した行：%@", ranges)))
            val records = checkNotNull(materials.library.changeAnalysis).records
            assertEquals(listOf("2_CN", "1_CN", "2_CN"), records.sortedBy { it.period }.map { it.className })
            assertEquals(listOf("1", "5", "6"), records.map { it.period }.sorted())
            assertEquals(listOf("架空科目1", "架空科目5", "架空科目6"), records.map { it.afterSubject }.sorted())
            assertTrue(records.all { it.changeDate == day.toString() })
        }
        verify()
        reopen()
        launch()
        files()
        detail("changes")
        verify()
        editor()
        compose.await(hasTestTag("change-apply") and isEnabled())
        editControl("change-edited-rows").performClick()
        editControl("change-saved-excluded").performClick()
        editControl("change-editor-row-3").performClick()
        val form = compose.onNodeWithTag("change-editor-form-3")
        form.performScrollToNode(hasTestTag("change-exclude-row"))
        compose.onNodeWithTag("change-exclude-row").assertIsOn().performClick().assertIsOff()
        compose.onNodeWithTag("change-derive-weekday").assertIsOff().performClick().assertIsOn()
        Espresso.pressBack()
        editControl("change-editor-row-4").performClick()
        val fourth = compose.onNodeWithTag("change-editor-form-4")
        for ((column, value) in row("2", 3).withIndex()) {
            if (column == 3) continue
            val field = "change-editor-field-$column"
            fourth.performScrollToNode(hasTestTag(field))
            compose.onNodeWithTag(field).performTextReplacement(value)
            Espresso.closeSoftKeyboard()
        }
        fourth.performScrollToNode(hasTestTag("change-exclude-row"))
        compose.onNodeWithTag("change-derive-weekday").assertIsOn()
        compose.onNodeWithTag("change-exclude-row").assertIsOn().performClick().assertIsOff()
        repeat(3) { Espresso.pressBack() }
        applyEdits()
        waitUntil("restored rows") { materials.changePreview == null && !materials.busy }
        fun restored() {
            val records = checkNotNull(materials.library.changeAnalysis).records.sortedBy { it.period }
            assertEquals(listOf("1", "2", "3", "5", "6"), records.map { it.period })
            assertEquals(listOf("2_CN", "2_CN", "2_CN", "1_CN", "2_CN"), records.map { it.className })
            assertTrue(records.all { it.changeDate == day.toString() && it.afterSubject == "架空科目${it.period}" })
            reveal(hasTestTag("change-skipped-rows") and hasText(tr("除外した行：%@", tr("%lld〜%lld行目", 200, 300))))
        }
        restored()
        reopen()
        launch()
        files()
        detail("changes")
        restored()
    }

    @Test fun failedSaveKeepsAllCorrectionsForTheNextConfirmation() {
        SampleData.fill(test)
        launch()
        files()
        pauseChecks()
        detail("changes")
        val old = materials.library.changeAnalysis
        val original = File(ordinary, "changes.json").readBytes()
        editor()
        val list = hasTestTag("detail-list") and hasAnyAncestor(isDialog())
        compose.onNode(list).performScrollToNode(hasText(tr("すべての行")))
        tap("すべての行")
        for (row in 2..3) {
            editControl("change-editor-row-$row").performClick()
            compose.onNodeWithTag("change-editor-form-$row").performScrollToNode(hasTestTag("change-editor-field-6"))
            compose.onNodeWithTag("change-editor-field-6").performTextReplacement("架空修正$row")
            Espresso.closeSoftKeyboard()
            Espresso.pressBack()
        }
        Espresso.pressBack()
        // The editor delays verification for 300 ms after the last field edit.
        compose.mainClock.advanceTimeBy(320)
        var message: String? = null
        blockWrites {
            applyEdits()
            waitUntil("failed saving the review") { materials.failed && !materials.busy }
            editControl("change-review-operation-warning").assertIsDisplayed()
            message = data.materials.changeFailureMessage
            assertEquals(old, materials.library.changeAnalysis)
            assertArrayEquals(original, File(ordinary, "changes.json").readBytes())
        }
        applyEdits()
        waitUntil("review saved") { !materials.busy && materials.changePreview == null }
        val result = checkNotNull(materials.library.changeAnalysis)
        val records = result.records
        assertEquals(4, records.size)
        assertEquals(old?.pendingTargets, result.pendingTargets)
        assertEquals(listOf("架空修正2", "架空修正3"), records.filter { it.sourceRow in listOf(2, 3) }.sortedBy { it.period }.map { it.afterSubject })
        assertEquals(old?.records?.filter { it.sourceRow !in listOf(2, 3) }, records.filter { it.sourceRow !in listOf(2, 3) })
        assertNull(data.materials.changeFailureMessage)
        assertEquals(tr("解析結果を保存できません。"), message)
    }
}
