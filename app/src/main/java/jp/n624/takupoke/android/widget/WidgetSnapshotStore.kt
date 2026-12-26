package jp.n624.takupoke.android.widget

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentCallbacks
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import jp.n624.takupoke.android.TakupokeApplication
import jp.n624.takupoke.core.widget.WidgetAppGroup
import jp.n624.takupoke.core.widget.WidgetSnapshotBuilder
import jp.n624.takupoke.core.widget.WidgetSnapshotPublication
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** The file the widgets read. Only the app writes it, and it is never backed up. */
@SuppressLint("StaticFieldLeak") // Only the application context is kept.
object WidgetSnapshotStore {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val publication = WidgetSnapshotPublication<WidgetSnapshotBuilder.Input>()
    private val drawing = Mutex()
    internal val shown = publication.shown
    private var context: Context? = null

    /** Call it in Application.onCreate, after the language is set. */
    @Synchronized
    fun initialize(context: Context) {
        if (this.context != null) return
        val application = context.applicationContext
        this.context = application
        scope.launch(Dispatchers.IO) {
            val saved = file(application)
            if (publication.hasPendingRemoval(saved) || saved.exists() && load(application)) refresh(application)
        }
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

    private fun file(context: Context) = File(context.noBackupFilesDir, WidgetAppGroup.fileName)

    private fun calendarAllowed(context: Context) =
        context.checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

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

    /** Reads the file again and draws every widget for the present time. */
    internal fun refresh(context: Context): Job = scope.launch {
        drawing.withLock {
            load(context)
            WidgetUpdates.redraw(context)
            WidgetUpdates.schedule(context, shown.value.snapshot)
        }
    }

    internal suspend fun load(context: Context) = withContext(Dispatchers.IO) {
        // Settings can reach disk before a queued cleanup, even when the permission itself is still granted.
        val calendars = withContext(Dispatchers.Main.immediate) {
            (context.applicationContext as? TakupokeApplication)?.startup?.awaitData()?.personalEvents
        }
        publication.load(file(context)) { selection ->
            calendars?.state?.value?.allowsWidgetSelection(selection) == true && calendarAllowed(context)
        }
    }
}
