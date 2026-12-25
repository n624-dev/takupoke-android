package jp.n624.takupoke.android.testing

import android.content.Intent
import java.time.LocalDate
import java.util.UUID
import jp.n624.takupoke.core.common.addingDays
import jp.n624.takupoke.core.common.schoolYear
import jp.n624.takupoke.core.countdown.CountdownDates
import jp.n624.takupoke.core.countdown.CountdownRange
import jp.n624.takupoke.core.countdown.CountdownRegistration
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.materials.ScopedMaterialSelection
import jp.n624.takupoke.core.special.SpecialScheduleKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

/**
 * Opens the data of [test] and fills it through the app's models: class 2_CN, the four documents, the
 * delivered data, school events and two countdowns. [test] must use [SampleData.network].
 * With [documents] false, no file is selected.
 */
fun SampleData.fill(test: TestData, documents: Boolean = true) {
    val data = test.data
    onMain {
        data.preferences.setupPresented.value = true
        data.preferences.timetableSelectedClasses.value = mainClass
        data.enterForeground()
    }
    waitUntil("the data opens") { data.state.value.readyForCurrentPeriod }
    if (documents) selectDocuments(test)

    runBlocking {
        val sources = listOf(
            data.mappings to "mapping-revision",
            data.links to "links-revision",
            data.times to "timetable-times-revision",
            data.syllabus to "syllabus-revision",
        )
        for ((source, name) in sources) source.download("sample-token", revision(name), test.network)
    }

    val year = today.schoolYear
    onMain {
        favoriteLinks.forEach(data.links::toggleFavorite)
        data.links.hide("sample-hidden")
        data.schoolEvents.fetch(year)
    }
    waitUntil("the school events arrive") {
        data.schoolEvents.state.value.let { year in it.saved && !it.busy }
    }

    runBlocking(Dispatchers.Main) {
        data.countdown.load()
        check(data.countdown.save(countdown("架空の提出日", today.addingDays(3))))
        check(data.countdown.save(countdown("架空の発表週間", today.addingDays(20), today.addingDays(24))))
        data.updateCountdown()
    }
}

/** The files stay in the test provider, so that a test can change them afterwards. */
fun SampleData.selectDocuments(test: TestData) {
    val data = test.data
    val timetable = TestFile("timetable.pdf", timetablePdf())
    val changes = TestFile("changes.xlsx", changesXlsx())
    val exam = TestFile("exam.pdf", examPdf())
    val returned = TestFile("return.pdf", returnPdf())

    /** Keeps the permission like the app's file chooser does. */
    fun selection(file: TestFile): ScopedMaterialSelection {
        targetContext.contentResolver.takePersistableUriPermission(file.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return ScopedMaterialSelection(file.uri.toString())
    }
    onMain {
        data.materials.selectFile(selection(timetable), MaterialKind.timetable)
        data.materials.selectFile(selection(changes), MaterialKind.changes)
        data.specialSchedules.importPDF(selection(exam), SpecialScheduleKind.exam)
        data.specialSchedules.importPDF(selection(returned), SpecialScheduleKind.examReturn)
    }
    waitUntil("the four documents are read", seconds = 60) {
        val materials = data.materials.state.value
        val specials = data.specialSchedules.state.value
        !materials.busy && !specials.busy &&
            materials.record(MaterialKind.timetable) != null && materials.record(MaterialKind.changes) != null &&
            SpecialScheduleKind.exam in specials.records && SpecialScheduleKind.examReturn in specials.records
    }
}

private fun countdown(title: String, start: LocalDate, end: LocalDate = start) = CountdownRegistration(
    UUID.randomUUID(),
    CountdownRegistration.Target.Personal(CountdownDates(title, listOf(CountdownRange(start, end)))),
)
