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
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.app.ActivityOptionsCompat
import jp.n624.takupoke.core.l10n.AppLanguage
import jp.n624.takupoke.core.l10n.L10n
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Source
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

    @Before fun show() {
        L10n.language = AppLanguage.JAPANESE
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = registry
        }
        compose.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                val choose = rememberMaterialDocumentPicker { source, selection -> selected += source to selection }
                Column {
                    Source.entries.forEach { source ->
                        TextButton({ choose(FileSelectionRequest(source)) }) { Text(source.rawValue) }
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
