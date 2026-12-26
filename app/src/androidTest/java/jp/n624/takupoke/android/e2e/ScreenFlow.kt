package jp.n624.takupoke.android.e2e

import android.database.sqlite.SQLiteDatabase
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import java.io.File
import jp.n624.takupoke.android.testing.*
import jp.n624.takupoke.core.l10n.tr
import org.junit.After
import org.junit.Rule

/** A private store across activity launches. Close the activity before copying its files. */
abstract class ScreenFlow {
    @get:Rule val compose = createEmptyComposeRule()
    protected val replies = SampleData.network()
    protected var test = TestData(replies)
        private set
    protected val data get() = test.data
    protected val root get() = test.context.noBackupFilesDir
    private var activity: LaunchedApp? = null

    protected fun launch() {
        check(activity == null)
        activity = LaunchedApp(test)
    }

    protected fun reopen() {
        activity?.close()
        activity = null
        test = test.relaunched()
    }

    @After fun closeStore() {
        activity?.close()
        test.close()
    }

    protected fun tap(key: String) = compose.tap(hasText(tr(key)) and hasClickAction())
    protected fun back() = compose.tap(hasContentDescription(tr("戻る")))
    protected fun visible(text: String) {
        compose.await(hasText(text))
        compose.onAllNodes(hasText(text), useUnmergedTree = true).onFirst().performScrollTo().assertIsDisplayed()
    }

    protected fun rejectWrite(key: String, block: () -> Unit) {
        val name = if (key.startsWith("countdown/")) "personal.sqlite" else "SchoolDocuments/documents.sqlite"
        SQLiteDatabase.openDatabase(File(root, name).path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.execSQL(
                "CREATE TRIGGER reject_write BEFORE INSERT ON document WHEN NEW.key = '$key' " +
                    "BEGIN SELECT RAISE(ABORT, 'fictional write failure'); END",
            )
            try {
                block()
            } finally {
                db.execSQL("DROP TRIGGER reject_write")
            }
        }
    }
}
