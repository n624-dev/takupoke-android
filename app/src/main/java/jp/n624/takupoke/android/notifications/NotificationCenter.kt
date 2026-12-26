package jp.n624.takupoke.android.notifications

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.core.app.NotificationCompat
import jp.n624.takupoke.android.R
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.notifications.NotificationCategory
import jp.n624.takupoke.core.notifications.NotificationContent
import jp.n624.takupoke.core.notifications.NotificationDelivery
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/** Channels, permission and posting. One instance is shared by the update notifications and the countdown. */
class NotificationCenter(context: Context) : NotificationDelivery {
    private val context = context.applicationContext
    private val manager = this.context.getSystemService(NotificationManager::class.java)
    private var permissionRequest: CompletableDeferred<Boolean>? = null
    private var permissionLauncher: (() -> Unit)? = null
    private val mutableGrants = MutableStateFlow(0)
    internal val grants = mutableGrants.asStateFlow()

    /** Also call this after the display language changed: channel names are shown in the device settings. */
    fun createChannels() {
        manager.deleteNotificationChannel("updates")
        manager.createNotificationChannels(NotificationCategory.entries.map { category ->
            val name = when (category) {
                NotificationCategory.changes -> tr("時間割変更")
                NotificationCategory.specials -> tr("試験・返却")
                NotificationCategory.countdown -> tr("カウントダウン")
            }
            NotificationChannel(category.channelId, name, NotificationManager.IMPORTANCE_DEFAULT).apply {
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            }
        })
    }

    override fun allowed(): Boolean = manager.areNotificationsEnabled()

    override fun allowed(category: NotificationCategory): Boolean = allowed() &&
        manager.getNotificationChannel(category.channelId)?.importance != NotificationManager.IMPORTANCE_NONE

    /** Needs [NotificationPermissionHost] in the visible screen; without it only the current permission is returned. */
    override suspend fun requestAuthorization(): Boolean = withContext(Dispatchers.Main.immediate) {
        val missing = Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        val launch = permissionLauncher
        if (missing && launch != null) {
            val request = permissionRequest ?: CompletableDeferred<Boolean>().also {
                permissionRequest = it
                try {
                    launch()
                } catch (error: Exception) {
                    // The next request must be able to ask again.
                    permissionRequest = null
                    throw error
                }
            }
            request.await()
        }
        allowed()
    }

    internal fun attach(launch: () -> Unit) { permissionLauncher = launch }

    internal fun detach(launch: () -> Unit) { if (permissionLauncher === launch) permissionLauncher = null }

    internal fun finishPermissionRequest(granted: Boolean) {
        permissionRequest?.complete(granted)
        permissionRequest = null
        if (granted) mutableGrants.value += 1
    }

    override fun shownRevisions(identifier: String): Set<String> = manager.activeNotifications
        .filter { it.tag == identifier }
        .mapNotNullTo(mutableSetOf()) { it.notification.extras.getString(REVISION) }

    /** Identifiers of the shown notifications of this app. */
    fun shownIdentifiers(): Set<String> = manager.activeNotifications.mapNotNullTo(mutableSetOf()) { it.tag }

    override fun send(content: NotificationContent) {
        check(allowed(content.category)) { "Notifications are off" }
        manager.notify(content.identifier, NOTIFICATION_ID, NotificationCompat.Builder(context, content.category.channelId)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(content.title)
            .setContentText(content.body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(content.body))
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(openingIntent(content))
            .addExtras(Bundle().apply { putString(REVISION, content.revision) })
            .setAutoCancel(true)
            .build())
    }

    override fun remove(identifiers: Collection<String>) = identifiers.forEach { manager.cancel(it, NOTIFICATION_ID) }

    /** The device's notification settings of this app. */
    fun settingsIntent(): Intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private fun openingIntent(content: NotificationContent): PendingIntent {
        val activity = requireNotNull(context.packageManager.getLaunchIntentForPackage(context.packageName)?.component)
        // An intent equal to the launcher's would only bring the task forward and drop the extras.
        val intent = Intent(ACTION_OPEN).setComponent(activity)
            .setIdentifier(content.identifier)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra(IDENTIFIER, content.identifier)
            .putExtra(REVISION, content.revision)
            .putExtra(DAYS, content.days.toTypedArray())
        content.information.forEach { (key, value) -> intent.putExtra(key, value) }
        return PendingIntent.getActivity(
            context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    companion object {
        const val ACTION_OPEN = "jp.n624.takupoke.android.OPEN_NOTIFICATION"
        const val IDENTIFIER = "identifier"
        const val REVISION = "revision"
        const val DAYS = "targetDays"
        private const val NOTIFICATION_ID = 1
    }
}

/** Shows the system's permission request for [NotificationCenter.requestAuthorization]. Place it once at the root. */
@Composable
fun NotificationPermissionHost(center: NotificationCenter) {
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        center.finishPermissionRequest(it)
    }
    val activity = LocalActivity.current
    DisposableEffect(center, launcher) {
        val launch = { if (Build.VERSION.SDK_INT >= 33) launcher.launch(Manifest.permission.POST_NOTIFICATIONS) }
        center.attach(launch)
        onDispose {
            center.detach(launch)
            // After a rotation the result still arrives; after the activity is closed it never does.
            if (activity?.isChangingConfigurations != true) center.finishPermissionRequest(false)
        }
    }
}
