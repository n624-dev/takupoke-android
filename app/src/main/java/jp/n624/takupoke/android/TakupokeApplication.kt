package jp.n624.takupoke.android

import android.app.Application
import android.app.NotificationManager
import android.content.res.Configuration
import androidx.work.WorkManager
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import jp.n624.takupoke.android.notifications.BackgroundRefreshHost
import jp.n624.takupoke.android.shell.ApplicationData
import jp.n624.takupoke.android.shell.applyAppLanguage
import jp.n624.takupoke.android.widget.WidgetSnapshotStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

open class TakupokeApplication : Application(), BackgroundRefreshHost {
    /** Device tests put their own data here before they start the activity. */
    lateinit var data: ApplicationData

    protected open fun createData() = ApplicationData(this)

    override fun onCreate() {
        super.onCreate()
        applyAppLanguage(this)
        PDFBoxResourceLoader.init(this)
        WidgetSnapshotStore.initialize(this)
        data = createData()
        data.notificationCenter.createChannels()
        removeOldSchedule()
        data.scope.launch { data.backgroundRefresh.schedule() }
    }

    /** The hourly work and the notification channel of version 0.1.1. */
    private fun removeOldSchedule() {
        WorkManager.getInstance(this).cancelUniqueWork("material-refresh")
        getSystemService(NotificationManager::class.java).deleteNotificationChannel("updates")
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyAppLanguage(this)
        data.notificationCenter.createChannels()
    }

    override suspend fun refreshInBackground() = withContext(Dispatchers.Main) { data.refreshInBackground() }
}
