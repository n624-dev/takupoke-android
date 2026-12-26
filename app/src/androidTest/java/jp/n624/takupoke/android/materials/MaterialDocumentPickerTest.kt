package jp.n624.takupoke.android.materials

import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.app.ActivityOptionsCompat
import jp.n624.takupoke.android.testing.SampleData
import jp.n624.takupoke.android.testing.TestData
import jp.n624.takupoke.android.testing.TestFile
import jp.n624.takupoke.android.testing.onMain
import jp.n624.takupoke.android.testing.waitUntil
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.l10n.AppLanguage
import jp.n624.takupoke.core.l10n.L10n
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Source
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.materials.ScopedMaterialSelection
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** The system's picker is replaced: requests are recorded and answered by the test. */
class MaterialDocumentPickerTest {
    @get:Rule val compose = createComposeRule()

    private val requests = mutableListOf<Pair<Int, Any?>>()
    private val registry = object : ActivityResultRegistry() {
        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
            requests += requestCode to input
        }
    }
    private val selected = mutableListOf<Pair<Source, ScopedMaterialSelection>>()
    private val restoration = StateRestorationTester(compose)
    private var showingFiles by mutableStateOf(true)
    private var period = SchoolDataPeriod.current()
    private var deliver: (Source, ScopedMaterialSelection) -> Unit = { _, _ -> }

    @Before fun show() {
        L10n.language = AppLanguage.JAPANESE
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = registry
        }
        restoration.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                MaterialDocumentPickerHost({ period }, selected = { source, selection ->
                    selected += source to selection
                    deliver(source, selection)
                }) {
                    if (showingFiles) Column {
                        val choose = LocalMaterialDocumentPicker.current
                        Source.entries.forEach { source ->
                            TextButton({ choose(FileSelectionRequest(source)) }) { Text(source.rawValue) }
                        }
                    }
                }
            }
        }
    }

    private fun answer(address: String?) = compose.runOnUiThread {
        val result = if (address == null) Activity.RESULT_CANCELED else Activity.RESULT_OK
        registry.dispatchResult(requests.last().first, result, address?.let { Intent().setData(Uri.parse(it)) })
    }

    private fun requestedTypes() = requests.map { (_, input) -> (input as Array<*>).toList() }

    @Test fun restoredResultWaitsForStorageWithoutTheOriginalScreen() = TestData().use { test ->
        val file = TestFile("restored.pdf", SampleData.timetablePdf())
        compose.onNodeWithText("timetable").performClick()
        compose.runOnIdle { showingFiles = false }
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle { deliver = test.data::selectDocument }
        answer(file.uri.toString())
        onMain {
            assertEquals(setOf(file.uri.toString()), test.data.files.reservedGrants())
            test.data.enterForeground()
        }
        waitUntil("the restored selection is saved") {
            test.data.materials.state.value.record(MaterialKind.timetable)?.source?.grant?.bookmark == file.uri.toString()
        }
        compose.runOnIdle {
            assertEquals(listOf(Source.timetable), selected.map { it.first })
            assertEquals(emptySet<String>(), test.data.files.reservedGrants())
        }
    }

    @Test fun aResultFromAnEarlierPeriodIsDiscarded() {
        compose.onNodeWithText("examReturn").performClick()
        compose.runOnIdle { period = SchoolDataPeriod(period.schoolYear + 1, 1) }
        answer("content://example.invalid/document/3")
        compose.runOnIdle { assertEquals(emptyList<Any>(), selected) }
    }

    @Test fun pickedDocumentGoesToTheRequestedFile() {
        compose.onNodeWithText("exam").performClick()
        // No provider answers for this address: a missing lasting permission must not lose the choice.
        answer("content://example.invalid/document/1")
        compose.onNodeWithText("changes").performClick()
        answer("content://example.invalid/document/2")
        compose.runOnIdle {
            assertEquals(
                listOf(
                    listOf("application/pdf"),
                    listOf("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
                ),
                requestedTypes(),
            )
            assertEquals(
                listOf(
                    Source.exam to ScopedMaterialSelection("content://example.invalid/document/1"),
                    Source.changes to ScopedMaterialSelection("content://example.invalid/document/2"),
                ),
                selected,
            )
        }
    }

    @Test fun closingThePickerKeepsEverythingAndAllowsAnotherRequest() {
        compose.onNodeWithText("timetable").performClick()
        compose.onNodeWithText("timetable").performClick()
        compose.runOnIdle { assertEquals(1, requests.size) }
        answer(null)
        compose.runOnIdle { assertEquals(emptyList<Any>(), selected) }
        compose.onNodeWithText("examReturn").performClick()
        compose.runOnIdle { assertEquals(2, requests.size) }
    }

    @Test fun instructionNamesTheFile() {
        assertEquals("時間割変更のExcelファイルを選んでください", FileSelectionRequest(Source.changes).instruction)
        assertEquals("通常時間割のPDFを選んでください", FileSelectionRequest(Source.timetable).instruction)
        assertEquals("試験時間割のPDFを選んでください", FileSelectionRequest(Source.exam).instruction)
    }
}
