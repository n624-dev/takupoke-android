package jp.n624.takupoke.android

import android.app.Application
import android.content.res.Configuration
import android.util.Log
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import jp.n624.takupoke.android.countdown.countdownReminders
import jp.n624.takupoke.android.notifications.BackgroundRefresh
import jp.n624.takupoke.android.notifications.BackgroundRefreshHost
import jp.n624.takupoke.android.notifications.NotificationCenter
import jp.n624.takupoke.android.shell.AppPreferences
import jp.n624.takupoke.android.shell.ApplicationData
import jp.n624.takupoke.android.shell.OkHttpNetwork
import jp.n624.takupoke.android.shell.SchoolDatabase
import jp.n624.takupoke.android.shell.applyAppLanguage
import jp.n624.takupoke.android.widget.WidgetSnapshotStore
import jp.n624.takupoke.core.common.HttpNetwork
import jp.n624.takupoke.core.countdown.CountdownReminders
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
    private val notificationCenter by lazy { NotificationCenter(this) }
    private val database by lazy { SchoolDatabase(this) }
    internal lateinit var startup: AppStartup

    protected open fun createNetwork(): HttpNetwork = OkHttpNetwork()

    override fun onCreate() {
        super.onCreate()
        applyAppLanguage(this)
        notificationCenter.createChannels()
        PDFBoxResourceLoader.init(this)
        val settings = AppPreferences.Loader { noBackupFilesDir }
        startup = AppStartup(scope, settings::load, {
            countdownReminders(this, database.personal, notificationCenter)
        }) { preferences, reminders ->
            ApplicationData(this, createNetwork(), preferences, database, backgroundRefresh, notificationCenter, reminders)
        }
        WidgetSnapshotStore.initialize(this)
        scope.launch { backgroundRefresh.schedule() }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyAppLanguage(this)
        notificationCenter.createChannels()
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
    createReminders: () -> CountdownReminders,
    private val createData: (AppPreferences, CountdownReminders) -> ApplicationData,
) {
    /** Alarms can deliver before settings are available, using the same receipts and delivery signal. */
    val reminders by lazy(createReminders)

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
            mutableState.value = State(data = createData(settings, reminders))
        }
    }
}
