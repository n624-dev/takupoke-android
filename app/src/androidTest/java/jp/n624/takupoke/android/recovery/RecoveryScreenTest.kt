package jp.n624.takupoke.android.recovery

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.MessageDigest
import jp.n624.takupoke.android.shell.NavigationHost
import jp.n624.takupoke.android.shell.Navigator
import jp.n624.takupoke.android.shell.TakupokeTheme
import jp.n624.takupoke.android.testing.*
import jp.n624.takupoke.core.common.MemoryPreferences
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.l10n.AppLanguage
import jp.n624.takupoke.core.l10n.L10n
import jp.n624.takupoke.core.pdf.*
import jp.n624.takupoke.core.recovery.*
import jp.n624.takupoke.core.special.SpecialScheduleAnalysis
import jp.n624.takupoke.core.special.SpecialScheduleKind
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class RecoveryScreenTest {
    @get:Rule val compose = createComposeRule()
    private val language = L10n.language
    private val scope = MainScope()
    private val setting = MemoryPreferences().usePDFRecovery.apply { value = true }
    private val period = SchoolDataPeriod(2026, 1)
    private val file = File.createTempFile("preview", ".pdf", targetContext.cacheDir)
    private val navigator = Navigator()
    private val ticks = Channel<Unit>(Channel.UNLIMITED)
    private val release = CompletableDeferred<Unit>()
    private lateinit var coordinator: PDFRecoveryCoordinator
    private var saved: PDFAnalysis? = null
    private var special: SpecialScheduleAnalysis? = null
    private var missing = false
    private var stall = false
    private var cancelled = false
    private var failSave = false
    private val attempts = mutableListOf<RecoveryPreview>()
    private val start = "端末内で復旧を開始"
    private val adopt = "この資料全体の結果を使用"

    @After fun close() {
        onMain {
            scope.cancel()
            release.complete(Unit)
            navigator.popToRoot()
        }
        file.delete()
        L10n.language = language
    }

    // Draw the same fictional page for the viewer and the ordered glyph reader.
    private fun layout(name: String): PDFPageLayout {
        val lines = InstrumentationRegistry.getInstrumentation().context.assets.open("recovery/$name.txt")
            .bufferedReader().use { it.readLines() }
        val (w, h, order) = lines.first().split(" ")
        val page = SyntheticPage(w.toDouble(), h.toDouble())
        val glyphs = mutableListOf<PDFGlyph>()
        val rules = mutableListOf<PDFRule>()
        lines.drop(1).forEachIndexed { line, command ->
            val (op, value, x, y, step) = command.split('\t')
            if (op == "L") {
                page.rule(value.toDouble(), x.toDouble(), y.toDouble(), step.toDouble())
                rules += PDFRule(value.toDouble(), x.toDouble(), y.toDouble(), step.toDouble())
            } else {
                page.write(value, x.toDouble(), y.toDouble(), step.toDouble(), 4.0)
                value.forEachIndexed { index, letter ->
                    glyphs += PDFGlyph(letter.toString(), x.toDouble() + index * step.toDouble(), y.toDouble(),
                        step.toDouble(), 4.0, line.takeIf { order == "1" }, glyphs.size.takeIf { order == "1" })
                }
            }
        }
        file.writeBytes(syntheticPdf(page))
        return PDFPageLayout(page.width, page.height, glyphs, rules)
    }

    private fun show(name: String, kind: RecoveryDocumentKind = RecoveryDocumentKind.timetable) {
        L10n.language = AppLanguage.JAPANESE
        val page = layout(name)
        val digest = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
        val source = RecoverySelectedSource(kind, file, digest, "example.pdf", file.name, period)
        val target = object : RecoveryTarget {
            override val timetable get() = saved
            override fun special(kind: SpecialScheduleKind) = special
            override fun isCurrent(source: RecoverySelectedSource) = !missing
            override suspend fun recoverySource(kind: RecoveryDocumentKind): RecoverySelectedSource? {
                if (stall) withContext(NonCancellable) { release.await() }
                if (cancelled) throw CancellationException()
                return source.takeUnless { missing }
            }
            override suspend fun adoptRecovery(preview: RecoveryPreview): RecoveryAdoptionResult {
                attempts += preview
                if (failSave) return RecoveryAdoptionResult.retryableFailure
                if (kind == RecoveryDocumentKind.timetable) saved = RecoveryConversion.timetable(preview)
                else special = RecoveryConversion.special(preview)
                return RecoveryAdoptionResult.saved
            }
        }
        coordinator = PDFRecoveryCoordinator(scope, setting, target, read = { _, _ -> listOf(page) },
            waits = RecoveryWaitWatch(scope, 1, 1) { ticks.receive() }, currentPeriod = { period })
        compose.setContent { TakupokeTheme { NavigationHost(navigator) {} } }
        open(kind)
    }

    private fun open(kind: RecoveryDocumentKind = RecoveryDocumentKind.timetable) {
        val session = RecoverySession(kind)
        compose.runOnIdle {
            navigator.push("recovery", { coordinator.cancel(session) }) { PDFRecoveryView(session, coordinator, setting) }
        }
        click(start)
    }

    private fun visible(text: String) = compose.onNodeWithText(text).performScrollTo().assertIsDisplayed()
    private fun click(text: String) = visible(text).assertIsEnabled().performClick()
    private fun closeScreen() = compose.onNodeWithContentDescription("閉じる").performClick()
    private fun ready() {
        compose.await(hasText("採用前に元のPDFと内容を確認してください。"))
        visible("採用する資料全体")
        visible("2026年度")
        assertTrue(attempts.isEmpty())
    }

    private fun accept() {
        click(adopt)
        visible("復旧結果を採用しました。")
        compose.onNodeWithText(adopt).assertDoesNotExist()
    }

    private fun lessons() = requireNotNull(saved).lessons.map {
        "${it.className} ${it.weekday} ${it.period} ${it.sourceText.replace('\n', '|')}"
    }

    @Test fun originalAndBlankFieldsSurviveFailedSaveUntilExplicitAcceptance() {
        show("week-missing-teacher")
        ready()
        visible("教員: 記載なし / 教室: 架空室丙")
        compose.onAllNodesWithText("空欄").assertCountEquals(38)
        click("元のPDFを確認")
        compose.await("saved-pdf-document")
        closeScreen()
        ready()
        failSave = true
        click(adopt)
        val warning = "復旧結果を保存できませんでした。確認済みの内容を保持しています。もう一度採用をお試しください。"
        visible(warning)
        assertNull(saved)
        visible("教員: 記載なし / 教室: 架空室丙")
        failSave = false
        accept()
        compose.onNodeWithText(warning).assertDoesNotExist()
        assertEquals(2, attempts.size)
        assertSame(attempts.first(), attempts.last())
        assertEquals(listOf("1_1 1 1 架空科目甲||架空室丙", "1_1 2 1 架空科目甲|架空教員乙|架空室丙"), lessons())
    }

    @Test fun parallelFieldsStayPairedAndClosingPreservesTheLastResult() {
        show("week-parallel")
        ready()
        val fields = listOf("科甲", "教員: 教甲 / 教室: 室甲", "科乙", "教員: 教乙 / 教室: 室乙")
        visible(fields.last())
        val boxes = fields.map { compose.onNodeWithText(it).assertIsDisplayed().fetchSemanticsNode().boundsInRoot }
        assertTrue(boxes.zipWithNext().all { (a, b) -> a.bottom <= b.top })
        accept()
        assertEquals(listOf("1_1 1 1 科甲|教甲|室甲", "1_1 1 1 科乙|教乙|室乙",
            "1_1 2 1 架空科目甲|架空教員乙|架空室丙", "1_2 1 2 科甲|教甲|室甲", "1_2 1 2 科乙|教乙|"), lessons())
        val previous = saved
        closeScreen()
        open()
        compose.await(hasText(adopt))
        click("元のPDFを確認")
        compose.await("saved-pdf-document")
        compose.runOnIdle { coordinator.cancel() }
        compose.onNodeWithTag("saved-pdf-document").assertDoesNotExist()
        closeScreen()
        assertFalse(navigator.canPop)
        assertSame(previous, saved)
        assertEquals(1, attempts.size)
    }

    @Test fun missingSourceAndStalledCancellationNeverOfferLateResults() {
        missing = true
        show("week-parallel")
        visible("最新の通常解析の失敗を確認できませんでした。この画面を閉じ、資料の解析画面で再解析してから復旧を開始してください。")
        compose.onNodeWithText(adopt).assertDoesNotExist()
        closeScreen()
        missing = false
        stall = true
        open()
        visible("保存済みのPDFを確認しています⋯")
        ticks.trySend(Unit)
        compose.await(hasText("このまま続ける"))
        click("このまま続ける")
        compose.onNodeWithText("時間がかかっています。このまま続けるか、中止するかを選んでください。").assertDoesNotExist()
        click("中止")
        ticks.trySend(Unit)
        val stalled = "中止した処理がまだ終わっていません。アプリを終了してから、開き直してください。保存済みの内容は変わりません。"
        compose.await(hasText(stalled))
        compose.onNodeWithText(start).assertDoesNotExist()
        release.complete(Unit)
        compose.await(hasText(start))
        compose.onNodeWithText(stalled).assertDoesNotExist()
        compose.onNodeWithText(adopt).assertDoesNotExist()
        stall = false
        cancelled = true
        click(start)
        visible("復旧を中止しました。")
        compose.onNodeWithText(adopt).assertDoesNotExist()
        cancelled = false
        click("復旧を最初からやり直す")
        ready()
        compose.onNodeWithText("復旧を中止しました。").assertDoesNotExist()
    }

    @Test fun mergedExamPeriodsKeepTheirClock() {
        show("exam-merged", RecoveryDocumentKind.exam)
        ready()
        visible("2026年4月1日 · 1・2限")
        visible("架空科目甲")
        visible("教員: 架空教員乙 / 教室: 架空教室丙")
        // The empty cells of the other days show the same clock.
        val clock = compose.onAllNodesWithText("08:00〜09:20").onFirst().performScrollTo().assertIsDisplayed()
        val teacher = compose.onNodeWithText("教員: 架空教員乙 / 教室: 架空教室丙").getUnclippedBoundsInRoot()
        assertTrue(clock.getUnclippedBoundsInRoot().top >= teacher.bottom)
        assertTrue(clock.getUnclippedBoundsInRoot().top - teacher.bottom < 16.dp)
        accept()
        assertEquals(listOf(1, 2), special!!.lessons.map { it.period })
        special!!.lessons.forEach {
            assertEquals("2026-04-01 3_IT 1-2 08:00〜09:20", "${it.date} ${it.className} ${it.spanStart}-${it.spanEnd} ${it.timeRange}")
            assertEquals(listOf("架空科目甲", "架空教員乙", "架空教室丙"), it.lines)
        }
    }

    @Test fun returnClocksDependOnTheDate() {
        show("return-merged", RecoveryDocumentKind.`return`)
        ready()
        for ((day, suffix, time) in listOf(Triple(1, "D", "10:30〜11:50"), Triple(2, "E", "12:50〜14:20"))) {
            visible("2026年4月${day}日 · 5・6限")
            visible("架空科目$suffix")
            visible("教員: 架空教員$suffix / 教室: 架空室$suffix")
            visible(time)
        }
        accept()
        assertEquals(listOf("01 1_1 5 10:30〜11:50 D", "01 1_1 6 10:30〜11:50 D",
            "02 1_1 5 12:50〜14:20 E", "02 1_1 6 12:50〜14:20 E", "01 2_ES 1 07:00〜07:40 A"),
            special!!.lessons.map { "${it.date.takeLast(2)} ${it.className} ${it.period} ${it.timeRange} ${it.lines.first().last()}" })
    }
}
