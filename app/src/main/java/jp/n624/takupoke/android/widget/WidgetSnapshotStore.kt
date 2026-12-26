package jp.n624.takupoke.android.widget

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentCallbacks
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import jp.n624.takupoke.android.TakupokeApplication
import jp.n624.takupoke.android.shell.clearedWidgetClass
import jp.n624.takupoke.core.widget.WidgetAppGroup
import jp.n624.takupoke.core.widget.WidgetSnapshot
import jp.n624.takupoke.core.widget.WidgetSnapshotBuilder
import jp.n624.takupoke.core.widget.WidgetSnapshotPublication
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** The file the widgets read. Only the app writes it, and it is never backed up. */
@SuppressLint("StaticFieldLeak") // Only the application context is kept.
object WidgetSnapshotStore {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val publication = WidgetSnapshotPublication<WidgetSnapshotBuilder.Input>()
    private val reader = WidgetSnapshotReader(scope, publication)
    internal val shown = publication.shown
    private var context: Context? = null

    /** Call it in Application.onCreate, after the language is set. */
    @Synchronized
    fun initialize(context: Context) {
        if (this.context != null) return
        val application = context.applicationContext
        this.context = application
        reader.start(application)
        var night = night(application.resources.configuration)
        application.registerComponentCallbacks(object : ComponentCallbacks {
            // Before Android 12 a widget's text keeps the colors it was drawn with.
            override fun onConfigurationChanged(newConfig: Configuration) {
                if (night(newConfig) == night) return
                night = night(newConfig)
                refresh(application)
            }

            @Deprecated("Deprecated in Java")
            override fun onLowMemory() = Unit
        })
    }

    private fun night(configuration: Configuration) = configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK

    /** Drops a build that is still running, because its data changed. `forgetRevision` makes the next one write again. */
    fun invalidate(forgetRevision: Boolean = false) {
        publication.invalidate(forgetRevision)
    }

    /**
     * Builds and writes the snapshot, and draws the widgets when it changed. Sources that are not ready leave the last
     * snapshot in place. `stillCurrent` is asked before the file is written.
     */
    suspend fun publish(outcome: WidgetSnapshotBuilder.Outcome, stillCurrent: () -> Boolean = { true }) {
        val context = context ?: return
        when (outcome) {
            WidgetSnapshotBuilder.Outcome.NotReady -> Unit
            WidgetSnapshotBuilder.Outcome.NoClass -> remove()
            is WidgetSnapshotBuilder.Outcome.Ready -> {
                val generation = publication.invalidate()
                val changed = withContext(Dispatchers.IO) {
                    val file = file(context)
                    val input = if (outcome.input.personal != null && !calendarAllowed(context)) {
                        outcome.input.copy(personal = null)
                    } else outcome.input
                    val data = publication.prepare(input, file, generation) { input.build() } ?: return@withContext false
                    withContext(Dispatchers.Main.immediate) { stillCurrent() } && publication.publish(data, input, file, generation)
                }
                if (changed) refresh(context)
            }
        }
    }

    /** Takes the school data out of the widgets. False when the file could not be deleted. */
    suspend fun remove(): Boolean {
        val context = context ?: return false
        return withContext(NonCancellable) {
            val removal = publication.remove { file(context) }
            if (removal.changed) refresh(context)
            removal.success
        }
    }

    /** Takes only the calendar events out, at once: the user turned them off or withdrew the access. */
    fun removePersonalEvents() {
        val context = context ?: return
        publication.hidePersonalEvents()
        scope.launch(Dispatchers.IO) {
            publication.markPersonalRemoval(file(context))
            refresh(context)
        }
    }

    internal fun refresh(context: Context) = reader.refresh(context)

    internal suspend fun load(context: Context) = reader.load(context)
}

private fun file(context: Context) = File(context.noBackupFilesDir, WidgetAppGroup.fileName)

private fun calendarAllowed(context: Context) =
    context.checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

internal class WidgetSnapshotReader(
    private val scope: CoroutineScope,
    private val publication: WidgetSnapshotPublication<*>,
    private val redraw: suspend (Context) -> Unit = WidgetUpdates::redraw,
    private val schedule: (Context, WidgetSnapshot?) -> Unit = WidgetUpdates::schedule,
) {
    private val drawing = Mutex()

    fun start(context: Context) {
        val startup = (context.applicationContext as TakupokeApplication).startup
        scope.launch(Dispatchers.IO) {
            val saved = file(context)
            if (!saved.exists() && !publication.hasPendingRemoval(saved)) return@launch
            if (startup.state.value.data == null) {
                refresh(context)
                // Also observe a successful retry. No broadcast or drawing lock waits for it.
                startup.state.first { it.data != null }
            }
            refresh(context)
        }
    }

    /** Reads the file again and draws every widget for the present time. */
    fun refresh(context: Context): Job = scope.launch {
        drawing.withLock {
            load(context)
            redraw(context)
            schedule(context, publication.shown.value.snapshot)
        }
    }

    suspend fun load(context: Context): Boolean = withContext(Dispatchers.Main.immediate) {
        val startup = (context.applicationContext as? TakupokeApplication)?.startup
        fun data() = startup?.state?.value?.data
        fun hasClass() = data()?.preferences?.timetableSelectedClasses?.value?.isNotEmpty()
        // Check and start removal on main so a later class selection can supersede it.
        if (hasClass() == false) {
            return@withContext withContext(NonCancellable) { publication.remove { file(context) }.changed }
        }
        withContext(Dispatchers.IO) {
            val selected = { hasClass() ?: !clearedWidgetClass(context.noBackupFilesDir).exists() }
            publication.load(file(context), selected) { selection ->
                if (!calendarAllowed(context)) false
                else data()?.personalEvents?.state?.value?.allowsWidgetSelection(selection)
            }
        }
    }
}
