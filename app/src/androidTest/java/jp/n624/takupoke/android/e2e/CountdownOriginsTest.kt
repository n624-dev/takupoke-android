package jp.n624.takupoke.android.e2e

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.test.espresso.Espresso
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.temporal.ChronoUnit
import java.util.UUID
import jp.n624.takupoke.android.testing.*
import jp.n624.takupoke.core.common.HttpRequest
import jp.n624.takupoke.core.common.HttpResponse
import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.common.schoolYear
import jp.n624.takupoke.core.countdown.*
import jp.n624.takupoke.core.events.SchoolEventsStore
import jp.n624.takupoke.core.l10n.tr
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class CountdownOriginsTest : ScreenFlow() {
    private val today = SampleData.today
    private val year = today.schoolYear
    private val exam = SampleData.examMonday
    private val model get() = data.countdown
    private val library get() = model.state.value.library
    private val key = "countdown/library"
    private val save get() = compose.onNodeWithTag("countdown-save")

    private fun manage() {
        compose.tap("tab-settings")
        compose.tap("countdown-settings")
        compose.await("countdown-automatic")
    }

    private fun automatic(mode: CountdownExamMode, progress: Boolean) {
        val original = library
        val settings = original.automatic.copy(enabled = true, mode = mode, preferences = CountdownPreferences(progressEnabled = progress))
        runBlocking { check(model.save(settings, original)) }
    }

    private fun calendar(announcement: LocalDate, title: String, differs: Boolean = false) {
        val url = "${SampleData.API}/events/source-status?schoolYear=$year&format=v2"
        val status = runBlocking { SampleData.network().read(HttpRequest(url, emptyMap()), 16384) }
        val last = exam.plusDays(if (differs) 4 else 3)
        val body = SampleData.eventsJson(title = "試験発表").decodeToString()
            .replace(today.toString(), announcement.toString())
            .replace("架空試験期間", title)
            .replace(
                "\"startDate\":\"$exam\",\"endDate\":\"${exam.plusDays(3)}\"",
                "\"startDate\":\"$exam\",\"endDate\":\"$exam\"},{\"startDate\":\"${exam.plusDays(2)}\",\"endDate\":\"$last\"",
            ).encodeToByteArray()
        val hash = MessageDigest.getInstance("SHA-256").digest(body).joinToString("") { "%02x".format(it) }
        val response = status.body.decodeToString().replace(Regex("sha256-[a-f0-9]{64}"), "sha256-$hash")
            .replace("matched", if (differs) "source_differs" else "matched")
        replies.answer("${SampleData.API}/events?schoolYear=$year&format=v2", body, "W/\"$hash\"", mapOf("Content-Type" to "application/json"))
        replies.answer(url) { HttpResponse(200, status.headers, response.encodeToByteArray()) }
    }

    @Test fun announcementProgressAndCustomLabelSurviveRelaunch() {
        val start = today.minusDays(3)
        calendar(start, "架空進捗試験")
        SampleData.fill(test, documents = false)
        automatic(CountdownExamMode.school, false)
        launch()
        val card = hasTestTag("countdown-home-card") and hasText("架空進捗試験")
        compose.await(card, unmerged = false)
        compose.onNode(card).assert(!hasText(CountdownPreferences.defaultProgressLabel))
        compose.onAllNodesWithTag("countdown-progress", useUnmergedTree = true).assertCountEquals(0)
        manage()
        compose.tap("countdown-automatic")
        tap("進捗を表示")
        visible(tr("%@・自動", JapaneseDateDisplay.full(start)))
        val field = compose.onNodeWithTag("countdown-progress-label")
        assertEquals(CountdownPreferences.defaultProgressLabel, field.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        val label = "架空準備期間"
        field.performScrollTo().performTextReplacement(label)
        Espresso.closeSoftKeyboard()
        save.assertIsEnabled().performClick()
        compose.await("countdown-automatic")
        reopen()
        launch()
        compose.await(card and hasText(label), unmerged = false)
        val bar = compose.onNodeWithTag("countdown-progress", useUnmergedTree = true)
        bar.assertContentDescriptionEquals(label)
        assertEquals(3f / ChronoUnit.DAYS.between(start, exam), bar.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current, 0.00001f)
        assertEquals(label, library.automatic.preferences.progressLabel)
        assertEquals(start, model.state.value.automaticProgress?.origin?.date)
    }

    @Test fun classOriginReadFailurePreservesThePrivateEntry() {
        SampleData.fill(test)
        automatic(CountdownExamMode.selectedClass, true)
        val progress = checkNotNull(runBlocking { model.previewAutomatic(library.automatic) }.progress)
        val start = today.minusDays(2)
        runBlocking { check(model.save(library.automatic, library, CountdownOriginEdit.Change(progress.key, start, false))) }
        val path = "countdown/progress/${checkNotNull(library.classProgressFile)}"
        val original = checkNotNull(data.database.school.read(path))
        val saved = library
        data.database.school.write(path, byteArrayOf(0))
        reopen()
        launch()
        manage()
        compose.tap("countdown-automatic")
        visible(tr("保存した起点日を読み込めないため、確認できる試験情報から自動で計算しています。"))
        for (action in listOf("この試験だけ起点日を変更", "起点日を設定")) compose.onNodeWithText(tr(action)).assertDoesNotExist()
        assertEquals(saved, library)
        assertArrayEquals(byteArrayOf(0), data.database.school.read(path))
        data.database.school.write(path, original)
        reopen()
        launch()
        manage()
        compose.tap("countdown-automatic")
        visible(tr("%@・カスタム", JapaneseDateDisplay.full(start)))
        assertArrayEquals(original, data.database.school.read(path))
    }

    @Test fun migrationFailureKeepsOriginalBytesAndUnlinkedDate() {
        val start = today.minusDays(4)
        val old = CountdownLibrary(version = 1, automatic = CountdownAutomatic(preferences = CountdownPreferences(progressStart = start)))
        val bytes = Json.encodeToString(CountdownLibrary.serializer(), old).encodeToByteArray()
        onMain { data.preferences.setupPresented.value = true }
        data.database.personal.write(key, bytes)
        rejectWrite(key) {
            launch()
            manage()
            visible(tr("カウントダウンを移行できません。前の設定を保持しています。"))
            assertEquals(old, library)
            assertArrayEquals(bytes, data.database.personal.read(key))
        }
        reopen()
        launch()
        manage()
        compose.tap("countdown-automatic")
        tap("自動表示を有効にする")
        visible(tr("以前の起点日（未紐付け）"))
        visible(JapaneseDateDisplay.full(start))
        assertEquals(old.migrateProgress(null).first, library)
    }

    @Test fun invalidDatesAndFailedSaveLeaveTheOriginalRegistration() {
        SampleData.fill(test, documents = false)
        val day = today.withDayOfMonth(1)
        val registration = CountdownRegistration(
            UUID.randomUUID(), CountdownRegistration.Target.Personal(CountdownDates("架空行事", listOf(CountdownRange(day, day)))),
        )
        runBlocking { check(model.save(registration)) }
        val original = library
        val saved = data.database.personal.read(key)
        fun edit() {
            manage()
            compose.tap(hasTestTag("countdown-list-card") and hasText("架空行事"))
            visible(JapaneseDateDisplay.full(day))
            tap("編集")
        }
        launch()
        edit()
        tap("終了日を設定")
        compose.tap("countdown-start-date")
        val second = day.plusDays(1)
        val locale = targetContext.resources.configuration.locales[0]
        val date = second.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.FULL).withLocale(locale))
        val cell = hasAnyAncestor(isDialog()) and shows(date) and hasClickAction()
        compose.await(cell, unmerged = false)
        compose.onNode(cell).performScrollTo().assertIsDisplayed().performTouchInput { click() }
        tap("完了")
        compose.onNodeWithTag("countdown-start-date").assert(hasText(JapaneseDateDisplay.full(second)))
        val invalid = tr("終了日は開始日以降にしてください。")
        visible(invalid)
        save.assertIsNotEnabled()
        tap("終了日を設定")
        compose.onNodeWithText(invalid).assertDoesNotExist()
        rejectWrite(key) {
            save.assertIsEnabled().performClick()
            visible(tr("カウントダウンを保存できません。前の設定を保持しています。"))
            assertEquals(original, library)
            assertArrayEquals(saved, data.database.personal.read(key))
        }
        reopen()
        launch()
        edit()
        compose.onNodeWithText(JapaneseDateDisplay.full(day.plusDays(1))).assertDoesNotExist()
        tap("進捗を表示")
        val warning = tr("進捗の起点日は、開始日より前に設定してください。")
        visible(warning)
        tap("進捗を表示")
        compose.onNodeWithText(warning).assertDoesNotExist()
        assertEquals(original, library)
    }

    @Test fun unavailableYearAndChangedTargetHaveSeparateWarningsAndRetry() {
        replies.offline = true
        onMain {
            data.preferences.setupPresented.value = true
            data.preferences.timetableSelectedClasses.value = SampleData.mainClass
            data.enterForeground()
        }
        waitUntil("school data ready") { data.state.value.readyForCurrentPeriod }
        SampleData.selectDocuments(test)
        onMain { data.schoolEvents.fetch(year) }
        waitUntil("required year unavailable") { data.schoolEvents.failed && !data.schoolEvents.busy }
        runBlocking { model.load() }
        automatic(CountdownExamMode.selectedClass, true)
        val original = library
        launch()
        manage()
        compose.tap("countdown-automatic")
        val missing = tr("必要な年度の学校行事を確認できませんでした。学校行事の設定から再試行できます。")
        visible(missing)
        tap("起点日を設定")
        visible(tr("起点日の変更を取り消す"))
        compose.onNodeWithText(missing).assertDoesNotExist()
        tap("自動表示を有効にする")
        visible(tr("対象の試験が変わりました。起点日を選び直してください。他の編集中の設定は保持しています。"))
        compose.onNodeWithText(tr("起点日の変更を取り消す")).assertDoesNotExist()
        back()
        assertEquals(original, library)
        compose.tap("countdown-add")
        tap("学校行事を選ぶ")
        val url = "${SampleData.API}/events?schoolYear=$year&format=v2"
        val count = replies.requests.count { it.url == url }
        val download = "この年度の学校行事を取得"
        tap(download)
        waitUntil("explicit request failed") { replies.requests.count { it.url == url } > count && !data.schoolEvents.busy }
        val failed = tr("学校行事を取得できませんでした。通信状態を確認して再試行してください。")
        visible(failed)
        compose.onNodeWithText(tr(download)).assertIsEnabled()
        replies.offline = false
        tap(download)
        compose.await(shows("架空試験期間"))
        compose.onNodeWithText(failed).assertDoesNotExist()
        assertEquals(original, library)
    }

    @Test fun unknownEventUpdateIsHiddenInResultsStatusAndCountdown() = eventDates(null)

    @Test fun knownEventUpdateAppearsInResultsStatusAndCountdown() = eventDates(Instant.parse("2032-04-03T05:06:00Z"))

    private fun eventDates(update: Instant?) {
        SampleData.fill(test, documents = false)
        val dates = CountdownDates("架空学校行事", listOf(CountdownRange(today, today)))
        val target = CountdownRegistration.Target.School(CountdownEventReference(year, "sample-today"), dates, "架空別名")
        assertTrue(runBlocking { model.save(CountdownRegistration(UUID.randomUUID(), target)) })
        val saved = data.schoolEvents.saved.getValue(year)
        val checked = requireNotNull(saved.lastEventsCheckedAt)
        SchoolEventsStore(root.toPath().resolve(SchoolEventsStore.directoryName)).save(saved.copy(fetchedAt = update))
        reopen()
        launch()

        fun checkRows() {
            val lastCheck = hasText(tr("行事データの更新確認")) and hasText(JapaneseDateDisplay.dateTime(checked))
            compose.await(lastCheck, unmerged = false)
            compose.onNode(lastCheck).assertExists()
            val label = hasText(tr("行事データの最終更新"))
            if (update == null) {
                compose.onNode(label).assertDoesNotExist()
                compose.onNodeWithText(JapaneseDateDisplay.dateTime(Instant.EPOCH)).assertDoesNotExist()
            } else {
                compose.onNode(label).assert(hasText(JapaneseDateDisplay.dateTime(update)))
            }
        }

        compose.tap("tab-settings")
        compose.tap("settings-school-events")
        compose.tap(hasContentDescription(tr("%@年度の学校行事の詳細を見る", year.toString())))
        compose.await("events-result")
        checkRows()
        back()
        back()
        compose.tap(hasText(tr("利用中のデータ")))
        compose.tap("status-events")
        compose.await("status-events-detail")
        checkRows()
        back()
        back()
        compose.tap("countdown-settings")
        compose.tap(hasTestTag("countdown-list-card") and hasText("架空別名"))
        visible(tr("出典"))
        checkRows()
    }

    @Test fun registeredAliasFollowsPublishedRangesAndSourceWarnings() {
        calendar(today.minusDays(2), "架空分割試験")
        SampleData.fill(test, documents = false)
        launch()
        manage()
        compose.tap("countdown-add")
        tap("学校行事を選ぶ")
        compose.tap(shows("架空分割試験"))
        compose.onNodeWithTag("countdown-name").performTextReplacement("架空別名")
        Espresso.closeSoftKeyboard()
        save.performClick()
        val card = hasTestTag("countdown-list-card") and hasText("架空別名")
        compose.await(card, unmerged = false)
        val registration = library.registrations.single { it.reference != null }
        val expected = listOf(CountdownRange(exam, exam), CountdownRange(exam.plusDays(2), exam.plusDays(3)))
        val target = registration.target as CountdownRegistration.Target.School
        assertEquals(CountdownEventReference(year, "sample-exam"), target.reference)
        assertEquals("架空別名", target.alias)
        assertEquals(expected, target.lastSaved.ranges)
        compose.tap(card)
        visible(tr("実施区間 %lld", 2))
        visible("架空分割試験")
        for (action in listOf("編集", "学校行事を選び直す", "削除")) compose.onNodeWithText(tr(action)).performScrollTo().assertIsEnabled()
        val warning = tr("学校の元PDFと配信データに差異があるため、配信元の更新待ちです。端末で再取得しても解消しません。")
        compose.onNodeWithText(warning).assertDoesNotExist()
        back()
        back()
        calendar(today.minusDays(2), "架空改訂試験", differs = true)
        compose.tap("settings-school-events")
        tap("学校行事の更新を確認")
        waitUntil("publisher update pending") { data.schoolEvents.sourcePresentation(year)?.updateWaiting == true }
        visible(warning)
        back()
        compose.tap("countdown-settings")
        compose.tap(card)
        visible("架空改訂試験")
        val revised = listOf(CountdownRange(exam, exam), CountdownRange(exam.plusDays(2), exam.plusDays(4)))
        val updated = model.state.value.cards.single { it.id == registration.id }
        assertEquals("架空別名", updated.title)
        assertEquals(revised, updated.dates?.ranges)
        visible(JapaneseDateDisplay.full(exam.plusDays(4)))
        visible(warning)
        assertEquals(listOf(registration.id), library.registrations.filter { it.reference != null }.map { it.id })
        compose.tap("tab-home")
        compose.await(shows(warning))
        compose.tap("tab-timetable")
        compose.tap("timetable-week-notice-disclosure")
        compose.await(shows(warning))
    }
}
