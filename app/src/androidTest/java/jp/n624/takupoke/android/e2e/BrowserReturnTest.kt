package jp.n624.takupoke.android.e2e

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import androidx.compose.material3.*
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.*
import androidx.test.platform.app.InstrumentationRegistry
import jp.n624.takupoke.android.shell.color
import jp.n624.takupoke.android.testing.*
import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.common.MainColor
import jp.n624.takupoke.core.common.schoolYear
import jp.n624.takupoke.core.l10n.tr
import org.junit.Assert.*
import org.junit.Test

class BrowserReturnTest : ScreenFlow() {
    @Test fun restoredFavoriteAndSyllabusOpenOnceAndReturnToTheSameLesson() {
        SampleData.fill(test)
        onMain {
            data.preferences.linkOpeningMode.value = "external"
            data.preferences.syllabusDepartmentID.value = "49"
            data.preferences.mainColor.value = MainColor.blue.rawValue
        }
        reopen()
        val urls = mutableListOf<String>()
        val runner = InstrumentationRegistry.getInstrumentation()
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action != Intent.ACTION_VIEW) return null
                assertTrue(intent.hasCategory(Intent.CATEGORY_BROWSABLE))
                urls += checkNotNull(intent.dataString)
                return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
            }
        }
        runner.addMonitor(monitor)
        try {
            launch()
            val day = SampleData.today
            visible(JapaneseDateDisplay.monthDayWithWeekday(day))
            compose.openLinks()
            val link = hasText("架空リンク2") and hasContentDescription(tr("お気に入り"))
            compose.tap(link)
            compose.onNode(link).assertIsDisplayed()
            assertEquals(listOf("https://example.invalid/sample-2"), urls)
            compose.tap("tab-timetable")
            val monday = SampleData.monday
            compose.scrollList("timetable-list", hasTestTag("timetable-week-grid"))
            compose.await("timetable-week-grid")
            compose.tap("timetable-card-$monday-1")
            fun checkLesson() {
                compose.onNodeWithTag("timetable-detail").assertIsDisplayed()
                for (value in listOf(JapaneseDateDisplay.full(monday), "架空科目A", "架空教員A", "架空室201")) {
                    compose.onNode(hasText(value) and hasAnyAncestor(hasTestTag("timetable-detail"))).performScrollTo().assertIsDisplayed()
                }
                compose.onNodeWithTag("syllabus-open").performScrollTo().assertIsEnabled().assert(hasText(tr("シラバスを開く")))
            }
            checkLesson()
            val expected = "https://syllabus.kosen-k.go.jp/Pages/PublicSyllabus?school_id=39&department_id=49" +
                "&subject_code=9001&year=${monday.schoolYear}&lang=ja"
            repeat(2) {
                compose.tap("syllabus-open")
                compose.await("syllabus-detail")
                compose.tap("syllabus-site")
                assertEquals(listOf("https://example.invalid/sample-2") + List(it + 1) { expected }, urls)
                compose.onNodeWithTag("syllabus-detail").assertIsDisplayed()
                back()
                checkLesson()
            }
            compose.tap("timetable-detail-close")
            compose.scrollList("timetable-list", hasTestTag("timetable-week-next"))
            compose.tap("timetable-week-next")
            checkAccent(MainColor.blue)
            compose.tap("tab-settings")
            compose.tap(hasText(MainColor.blue.title))
            compose.tap(hasText(MainColor.red.title))
            assertEquals(MainColor.red.rawValue, data.preferences.mainColor.value)
            compose.tap("tab-timetable")
            checkAccent(MainColor.red)
        } finally {
            runner.removeMonitor(monitor)
        }
    }

    private fun checkAccent(accent: MainColor) {
        val start = SampleData.monday.plusWeeks(1)
        val end = start.plusDays(6)
        val tag = "timetable-week-calendar"
        compose.scrollList("timetable-list", hasTestTag(tag))
        val calendar = compose.onNodeWithTag(tag).performScrollTo().assertIsDisplayed()
        calendar.assertContentDescriptionEquals(tr("%@から%@", JapaneseDateDisplay.monthDay(start), JapaneseDateDisplay.monthDay(end)))
        val dark = targetContext.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        val scheme = when {
            Build.VERSION.SDK_INT < 31 -> if (dark) darkColorScheme() else lightColorScheme()
            dark -> dynamicDarkColorScheme(targetContext)
            else -> dynamicLightColorScheme(targetContext)
        }
        val expected = checkNotNull(accent.color(dark)).copy(alpha = if (dark) .32f else .2f).compositeOver(scheme.surface)
        val pixels = calendar.captureToImage().toPixelMap()
        val counts = mutableMapOf<Int, Int>()
        for (x in 0 until pixels.width) for (y in 0 until pixels.height) {
            val color = pixels[x, y].toArgb()
            counts[color] = counts.getOrDefault(color, 0) + 1
        }
        assertEquals(expected.toArgb(), counts.maxBy { it.value }.key)
    }
}
