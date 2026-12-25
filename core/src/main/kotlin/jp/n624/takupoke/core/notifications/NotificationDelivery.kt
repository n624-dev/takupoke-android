package jp.n624.takupoke.core.notifications

/** One channel for each notification type, so each can also be turned off in the device settings. */
enum class NotificationCategory(val channelId: String) {
    CHANGES("schedule-changes"), SPECIALS("special-schedules"), COUNTDOWN("countdown");

    companion object {
        fun of(kind: ScheduleUpdateNotice.Kind) = if (kind == ScheduleUpdateNotice.Kind.CHANGES) CHANGES else SPECIALS
    }
}

/** A notification to post. [identifier] replaces an earlier notification with the same identifier. */
data class NotificationContent(
    val identifier: String,
    val category: NotificationCategory,
    val title: String,
    val body: String,
    val revision: String,
    /** Extra values delivered back when the notification is opened. */
    val information: Map<String, String> = emptyMap(),
    val days: List<String> = emptyList(),
)

/** The system's notification service, separated so the update logic can be tested without a device. */
interface NotificationDelivery {
    /** Whether the app may post notifications at all. */
    fun allowed(): Boolean

    /** Whether this type can be posted now: the app is allowed and the type's channel is not turned off. */
    fun allowed(category: NotificationCategory): Boolean

    /** Asks for permission when the system still offers to; returns the resulting permission. */
    suspend fun requestAuthorization(): Boolean

    /** Revisions of the shown notifications with this identifier. */
    fun shownRevisions(identifier: String): Set<String>

    /** Throws when the system refuses the notification. */
    fun send(content: NotificationContent)

    fun remove(identifiers: Collection<String>)
}
