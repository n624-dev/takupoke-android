package jp.n624.takupoke.android.personal

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.database.Cursor
import android.database.sqlite.SQLiteException
import android.net.Uri
import android.os.Bundle
import android.provider.CalendarContract
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import jp.n624.takupoke.core.common.PreferenceStore
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.personal.PersonalCalendar
import jp.n624.takupoke.core.personal.PersonalEvent
import jp.n624.takupoke.core.personal.PersonalEventColor
import jp.n624.takupoke.core.personal.PersonalEventSource
import jp.n624.takupoke.core.personal.PersonalEventsAccess
import jp.n624.takupoke.core.personal.PersonalEventsModel
import jp.n624.takupoke.core.personal.PersonalEventsReadException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.plus
import kotlinx.coroutines.withContext

/** Read-only access to the device's calendars. Nothing is written to them, sent or logged. */
class CalendarPersonalEventSource(
    private val context: Context,
    private val defaults: PreferenceStore,
) : PersonalEventSource {
    private var permissionLauncher: (() -> Unit)? = null
    /** Completed with whether the system answered. */
    private var permissionRequest: CompletableDeferred<Boolean>? = null
    private var observer: ContentObserver? = null

    override suspend fun access(): PersonalEventsAccess = when {
        isGranted() -> PersonalEventsAccess.allowed
        defaults.boolean(askedKey).value -> PersonalEventsAccess.denied
        else -> PersonalEventsAccess.notDetermined
    }

    private fun isGranted() =
        context.checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

    /** Needs [CalendarPermissionHost] in the visible screen; without it only the current permission is returned. */
    override suspend fun requestAccess(): PersonalEventsAccess = withContext(Dispatchers.Main.immediate) {
        val launch = permissionLauncher
        if (!isGranted() && launch != null) {
            val request = permissionRequest ?: CompletableDeferred<Boolean>().also {
                permissionRequest = it
                launch()
            }
            if (request.await()) defaults.boolean(askedKey).value = true
        }
        access()
    }

    internal fun attach(launch: () -> Unit) {
        permissionLauncher = launch
    }

    internal fun detach(launch: () -> Unit) {
        if (permissionLauncher === launch) permissionLauncher = null
    }

    internal fun finishPermissionRequest(answered: Boolean) {
        permissionRequest?.complete(answered)
        permissionRequest = null
    }

    override suspend fun calendars(): List<PersonalCalendar> = read { storedCalendars().map { it.calendar } }

    override suspend fun events(calendars: Set<String>, start: Instant, end: Instant): List<PersonalEvent> = read {
        val chosen = storedCalendars().filter { it.calendar.id in calendars }.associateBy { it.rowID }
        // Without a selection the provider would return every calendar.
        if (chosen.isEmpty()) return@read emptyList()
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon()
            .also { ContentUris.appendId(it, start.toEpochMilli()) }
            .also { ContentUris.appendId(it, end.toEpochMilli()) }
            .build()
        val selection = "${CalendarContract.Instances.CALENDAR_ID} IN (${chosen.keys.joinToString()})"
        rows(uri, eventColumns, selection) { row -> chosen[row.getLong(0)]?.let { event(row, it.calendar) } }
    }

    private class StoredCalendar(val rowID: Long, val calendar: PersonalCalendar)

    private fun storedCalendars(): List<StoredCalendar> =
        rows(CalendarContract.Calendars.CONTENT_URI, calendarColumns) { row ->
            val rowID = row.getLong(0)
            val account = row.getString(2).orEmpty()
            val type = row.getString(3).orEmpty()
            val identity = listOf(type, account, row.getString(4).orEmpty())
            StoredCalendar(
                rowID,
                PersonalCalendar(
                    id = "$rowID-${digest(identity)}",
                    title = row.getString(1).orEmpty(),
                    account = account,
                    accountID = "$type|$account",
                    color = if (row.isNull(5)) null else color(row.getInt(5)),
                ),
            )
        }.sortedWith(
            compareBy<StoredCalendar>(
                { it.calendar.account }, { it.calendar.accountID }, { it.calendar.title }, { it.calendar.id },
            )
        )

    private fun event(row: Cursor, calendar: PersonalCalendar): PersonalEvent? {
        if (row.isNull(2) || row.isNull(3)) return null
        val begin = row.getLong(2)
        val end = row.getLong(3)
        if (begin > end) return null
        val span = if (row.getInt(4) != 0) {
            // All-day events are stored as midnights in UTC; the end is the midnight after the last day.
            PersonalEvent.Span.AllDay(utcDay(begin), utcDay(maxOf(begin, end - 1)))
        } else {
            PersonalEvent.Span.Timed(Instant.ofEpochMilli(begin), Instant.ofEpochMilli(end))
        }
        return PersonalEvent(
            // Repeated events share an identifier; the start tells them apart.
            id = "${row.getLong(1)}|$begin",
            title = row.getString(5).orEmpty().trim().ifEmpty { tr("（タイトルなし）") },
            calendarTitle = calendar.title,
            location = row.getString(6).orEmpty().trim().ifEmpty { null },
            span = span,
            color = calendar.color,
        )
    }

    private fun utcDay(millis: Long): LocalDate = Instant.ofEpochMilli(millis).atOffset(ZoneOffset.UTC).toLocalDate()

    private fun color(value: Int) = PersonalEventColor(
        red = (value shr 16 and 0xFF) / 255.0,
        green = (value shr 8 and 0xFF) / 255.0,
        blue = (value and 0xFF) / 255.0,
    )

    /** Row numbers can be used again for another calendar. The account's name itself is not saved with the choice. */
    private fun digest(identity: List<String>): String =
        MessageDigest.getInstance("SHA-256").digest(identity.joinToString("\u0000").encodeToByteArray())
            .take(8).joinToString("") { "%02x".format(it) }

    private fun <T : Any> rows(uri: Uri, columns: Array<String>, selection: String? = null, map: (Cursor) -> T?): List<T> {
        val cursor = context.contentResolver.query(uri, columns, selection, null, null) ?: throw PersonalEventsReadException()
        return cursor.use {
            buildList { while (it.moveToNext()) map(it)?.let(::add) }
        }
    }

    /** The provider's own messages are dropped: they could name an event. */
    private suspend fun <T> read(block: () -> List<T>): List<T> = withContext(Dispatchers.IO) {
        if (!isGranted()) return@withContext emptyList()
        try {
            block()
        } catch (_: SecurityException) {
            emptyList() // The permission was removed meanwhile; the model checks it again.
        } catch (_: SQLiteException) {
            throw PersonalEventsReadException()
        } catch (_: IllegalStateException) {
            throw PersonalEventsReadException()
        } catch (_: IllegalArgumentException) {
            throw PersonalEventsReadException()
        }
    }

    override fun observe(onChange: (() -> Unit)?) {
        observer?.let(context.contentResolver::unregisterContentObserver)
        observer = null
        if (onChange == null || !isGranted()) return
        val created = object : ContentObserver(null) {
            override fun onChange(selfChange: Boolean) = onChange()
        }
        try {
            context.contentResolver.registerContentObserver(CalendarContract.CONTENT_URI, true, created)
            observer = created
        } catch (_: SecurityException) {
            // Without the permission or a calendar provider the events are read again when the app is opened.
        }
    }

    private companion object {
        const val askedKey = "personalEventsPermissionAsked"
        val calendarColumns = arrayOf(
            CalendarContract.Calendars._ID,
            CalendarContract.Calendars.CALENDAR_DISPLAY_NAME,
            CalendarContract.Calendars.ACCOUNT_NAME,
            CalendarContract.Calendars.ACCOUNT_TYPE,
            CalendarContract.Calendars.OWNER_ACCOUNT,
            CalendarContract.Calendars.CALENDAR_COLOR,
        )
        val eventColumns = arrayOf(
            CalendarContract.Instances.CALENDAR_ID,
            CalendarContract.Instances.EVENT_ID,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END,
            CalendarContract.Instances.ALL_DAY,
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.EVENT_LOCATION,
        )
    }
}

/** Shows the system's permission request while the settings screen is open. */
@Composable
internal fun CalendarPermissionHost(source: CalendarPersonalEventSource) {
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        source.finishPermissionRequest(answered = true)
    }
    val activity = LocalActivity.current
    DisposableEffect(source, launcher) {
        val launch = { launcher.launch(Manifest.permission.READ_CALENDAR) }
        source.attach(launch)
        onDispose {
            source.detach(launch)
            // Only a rotated screen still receives the answer; otherwise the next request must be able to ask again.
            if (activity?.isChangingConfigurations != true) source.finishPermissionRequest(answered = false)
        }
    }
}

/** The model for `ApplicationData`. It reads the permission and the calendars again whenever the app is opened. */
fun createPersonalEventsModel(
    context: Context,
    defaults: PreferenceStore,
    scope: CoroutineScope,
    scheduleWidgetSnapshot: () -> Unit,
    removeWidgetPersonalEvents: () -> Unit,
    source: PersonalEventSource = CalendarPersonalEventSource(context.applicationContext, defaults),
): PersonalEventsModel {
    // Not `Main.immediate`: the model must not run its coroutines in place.
    val model = PersonalEventsModel(
        source, defaults, scope + Dispatchers.Main, scheduleWidgetSnapshot, removeWidgetPersonalEvents,
    )
    (context.applicationContext as? Application)?.registerActivityLifecycleCallbacks(
        object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) = model.refresh()
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        }
    )
    return model
}
