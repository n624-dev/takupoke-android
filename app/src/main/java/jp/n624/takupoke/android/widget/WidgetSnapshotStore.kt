package jp.n624.takupoke.android.widget

import android.annotation.SuppressLint
import android.content.ComponentCallbacks
import android.content.Context
import android.content.res.Configuration
import jp.n624.takupoke.core.widget.WidgetAppGroup
import jp.n624.takupoke.core.widget.WidgetSnapshot
import jp.n624.takupoke.core.widget.WidgetSnapshotBuilder
import jp.n624.takupoke.core.widget.WidgetSnapshotPublication
import java.io.File
import java.io.IOException
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** The file the widgets read. Only the app writes it, and it is never backed up. */
@SuppressLint("StaticFieldLeak") // Only the application context is kept.
object WidgetSnapshotStore {
    /** What the widgets draw; a running Glance session follows it. */
    internal data class Shown(val snapshot: WidgetSnapshot?, val at: Instant)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val publication = WidgetSnapshotPublication<WidgetSnapshotBuilder.Input>()
    private val drawing = Mutex()
    private val mutable = MutableStateFlow(Shown(null, Instant.EPOCH))
    internal val shown: StateFlow<Shown> = mutable
    private var context: Context? = null

    /** Call it in Application.onCreate, after the language is set. */
    @Synchronized
    fun initialize(context: Context) {
        if (this.context != null) return
        val application = context.applicationContext
        this.context = application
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
                val changed = withContext(Dispatchers.Default) {
                    val file = file(context)
                    val data = publication.prepare(outcome.input, file, generation) { outcome.input.build() }
                    data != null && stillCurrent() && publication.publish(data, outcome.input, file, generation)
                }
                if (changed) refresh(context)
            }
        }
    }

    /** Takes the school data out of the widgets. False when the file could not be deleted. */
    fun remove(): Boolean {
        val context = context ?: return false
        val removal = publication.remove(file(context))
        if (removal.changed) refresh(context)
        return removal.success
    }

    /** Takes only the calendar events out, at once: the user turned them off or withdrew the access. */
    fun removePersonalEvents() {
        val context = context ?: return
        val changed = publication.rewrite(file(context)) { data ->
            WidgetAppGroup.decode(data)?.withoutPersonalEvents()?.let(WidgetAppGroup::encode)
        }
        if (changed) refresh(context)
    }

    /** Reads the file again and draws every widget for the present time. */
    internal fun refresh(context: Context): Job = scope.launch {
        drawing.withLock {
            load(context)
            WidgetUpdates.redraw(context)
            WidgetUpdates.schedule(context, mutable.value.snapshot)
        }
    }

    internal suspend fun load(context: Context) = withContext(Dispatchers.IO) {
        val data = try {
            file(context).readBytes()
        } catch (_: IOException) {
            null
        }
        mutable.value = Shown(data?.let(WidgetAppGroup::decode), Instant.now())
    }
}
