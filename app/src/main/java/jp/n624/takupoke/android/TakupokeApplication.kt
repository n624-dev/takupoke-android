package jp.n624.takupoke.android

import android.app.Application
import android.content.res.Configuration
import android.util.Log
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import jp.n624.takupoke.android.notifications.BackgroundRefresh
import jp.n624.takupoke.android.notifications.BackgroundRefreshHost
import jp.n624.takupoke.android.notifications.NotificationCenter
import jp.n624.takupoke.android.shell.AppPreferences
import jp.n624.takupoke.android.shell.ApplicationData
import jp.n624.takupoke.android.shell.applyAppLanguage
import jp.n624.takupoke.android.widget.WidgetSnapshotStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

open class TakupokeApplication : Application(), BackgroundRefreshHost {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val backgroundRefresh by lazy { BackgroundRefresh(this) }
    internal lateinit var startup: AppStartup

    protected open fun createData(preferences: AppPreferences) =
        ApplicationData(this, preferences = preferences, backgroundRefresh = backgroundRefresh)

    override fun onCreate() {
        super.onCreate()
        applyAppLanguage(this)
        NotificationCenter(this).createChannels()
        PDFBoxResourceLoader.init(this)
        WidgetSnapshotStore.initialize(this)
        val settings = AppPreferences.Loader { noBackupFilesDir }
        startup = AppStartup(scope, settings::load, ::createData)
        scope.launch { backgroundRefresh.schedule() }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyAppLanguage(this)
        NotificationCenter(this).createChannels()
    }

    override suspend fun refreshInBackground() {
        withContext(Dispatchers.Main) {
            startup.retry()
            startup.awaitData()?.refreshInBackground()
        }
    }
}

/** Shared by the activity and workers. Only a successful settings read can construct the models. */
internal class AppStartup(
    private val scope: CoroutineScope,
    private val load: suspend () -> AppPreferences,
    private val createData: (AppPreferences) -> ApplicationData,
) {
    data class State(val data: ApplicationData? = null, val failed: Boolean = false)

    private val mutableState = MutableStateFlow(State())
    val state = mutableState.asStateFlow()

    init {
        start()
    }

    fun retry() {
        if (state.value.failed) start()
    }

    suspend fun awaitData(): ApplicationData? = state.first { it.failed || it.data != null }.data

    private fun start() {
        mutableState.value = State()
        scope.launch {
            val settings = try {
                load()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w("Preferences", "Could not open settings (${error.javaClass.simpleName})")
                mutableState.value = State(failed = true)
                return@launch
            }
            mutableState.value = State(data = createData(settings))
        }
    }
}
