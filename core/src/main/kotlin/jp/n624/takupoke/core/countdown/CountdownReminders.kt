package jp.n624.takupoke.core.countdown

import java.io.File
import java.io.RandomAccessFile
import java.time.Instant
import java.util.UUID
import jp.n624.takupoke.core.common.DocumentStore
import jp.n624.takupoke.core.common.InstantSerializer
import jp.n624.takupoke.core.common.storageJson
import jp.n624.takupoke.core.common.writeAtomically
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.notifications.NotificationCategory
import jp.n624.takupoke.core.notifications.NotificationContent
import jp.n624.takupoke.core.notifications.NotificationDelivery
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable

/** A reminder kept until its time. The same list is used by the app and by the alarm receiver. */
@Serializable
data class CountdownReservation(
    val identifier: String,
    val target: CountdownNoticeTarget,
    val title: String,
    @Serializable(with = InstantSerializer::class) val fireAt: Instant,
    val classScope: String? = null,
    @Serializable(with = InstantSerializer::class) val expiresAt: Instant? = null,
    val caveat: CountdownCaveat? = null,
) {
    constructor(notice: CountdownNotice) : this(
        notice.identifier, notice.target, notice.title, notice.fireAt, notice.classScope, notice.expiresAt, notice.caveat,
    )

    /**
     * Tells a shown notification of the same identifier apart from one for an earlier date, title or target.
     * The note about an uncertain date does not count: it must not repeat a notification.
     */
    val revision: String get() = listOf(target.key, fireAt.epochSecond, classScope ?: title).joinToString("\n")

    val isPrivate: Boolean get() = identifier.startsWith(CountdownNotice.privatePrefix)
}

/** What the reminders should be after an update of the countdown. */
data class CountdownNoticePlan(
    val desired: List<CountdownNotice>,
    val cards: Map<CountdownNoticeTarget, CountdownCard>,
    /** The class whose exam reservations stay because the exam dates cannot be read now. */
    val keptClassScope: String? = null,
    val keepsSchoolExams: Boolean = false,
    val activeReminderKeys: Set<String> = emptySet(),
)

/** Wakes the app once at the given time, or never again when it is null. */
fun interface CountdownAlarm {
    fun set(at: Instant?)
}

/**
 * Keeps the reserved reminders in [documents] and one alarm for the earliest of them. Android forgets alarms on
 * a restart or an update, and reports none back, so the saved list is what counts.
 */
class CountdownReminders(
    private val documents: DocumentStore,
    private val delivery: NotificationDelivery,
    private val alarm: CountdownAlarm,
    /** Identifiers of all shown notifications of the app. */
    private val shown: () -> Set<String>,
    private val receipt: File,
    private val now: () -> Instant = Instant::now,
) {
    private val mutableDeliveries = MutableStateFlow(0)
    val deliveries = mutableDeliveries.asStateFlow()
    private var unsavedReceipt: String? = null
    private val spare = File(receipt.path + ".reserve")

    @Serializable
    private data class Saved(val reservations: List<CountdownReservation>, val batch: String = "legacy")

    /** Null when the list cannot be read. */
    private fun saved(): Saved? = try {
        val bytes = documents.read(RESERVATIONS)
        if (bytes == null) Saved(emptyList())
        else storageJson.decodeFromString(Saved.serializer(), bytes.decodeToString())
    } catch (_: Exception) {
        null
    }

    // A failed database write may leave a consumed prefix in this sorted batch. The separate
    // receipt contains only its random batch ID and remaining count, even for private reminders.
    private fun Saved.remaining(): List<CountdownReservation> {
        if (reservations.isEmpty()) return reservations
        fun count(text: String?): Int? {
            if (text == null || text.substringBefore('/') != batch) return null
            return text.substringAfter('/').toIntOrNull()?.takeIf { it in 0..reservations.size }
        }
        val recorded = runCatching { receipt.takeIf { it.isFile }?.readText() }.getOrNull()
        // Ignore a torn in-place write. Repeating a reminder is safer than skipping one.
        val fallback = runCatching {
            val text = spare.takeIf { it.isFile }?.readText()?.trimEnd() ?: return@runCatching null
            text.substringBefore('\n').takeIf { text == "$it\n$it" }
        }.getOrNull()
        // Both writes can succeed at different times for the same batch. The remaining count only decreases.
        val remaining = listOfNotNull(count(unsavedReceipt), count(recorded), count(fallback)).minOrNull()
        return if (remaining == null) reservations else reservations.takeLast(remaining)
    }

    private fun arm(reservations: List<CountdownReservation>) {
        runCatching<Unit> {
            if (reservations.isEmpty()) spare.delete()
            else if (spare.length() != RECEIPT_BYTES.toLong()) spare.writeAtomically(ByteArray(RECEIPT_BYTES))
        }
        alarm.set(reservations.minOfOrNull { it.fireAt })
    }

    private fun record(text: String): Boolean = runCatching {
        receipt.writeAtomically(text.encodeToByteArray())
    }.recoverCatching {
        // No room for a temporary file. Overwrite the block allocated when the alarm was set.
        RandomAccessFile(spare, "rw").use {
            it.write("$text\n$text".padEnd(RECEIPT_BYTES).encodeToByteArray())
            it.fd.sync()
        }
    }.isSuccess

    private fun ordered(reservations: List<CountdownReservation>): List<CountdownReservation> =
        reservations.sortedWith(compareBy({ it.fireAt }, { it.identifier }))

    private fun save(
        reservations: List<CountdownReservation>, previous: Saved? = null, waiting: List<CountdownReservation> = emptyList(),
    ) {
        val value = Saved(ordered(reservations), UUID.randomUUID().toString())
        val bytes = storageJson.encodeToString(Saved.serializer(), value).encodeToByteArray()
        try {
            documents.write(RESERVATIONS, bytes)
        } catch (error: Exception) {
            if (previous == null || waiting.size == previous.reservations.size) throw error
            val text = "${previous.batch}/${waiting.size}"
            val recorded = record(text)
            unsavedReceipt = if (recorded) null else text
            try {
                documents.write(RESERVATIONS, bytes)
            } catch (retry: Exception) {
                alarm.set(waiting.minOfOrNull { it.fireAt })
                if (recorded && waiting == reservations) return
                throw retry
            }
        }
        unsavedReceipt = null
        receipt.delete()
        arm(value.reservations)
    }

    private val allowed: Boolean get() = delivery.allowed(NotificationCategory.countdown)

    /** Matches the reservations and the shown reminders with [plan], and returns the text for each enabled target. */
    fun reconcile(plan: CountdownNoticePlan): Map<CountdownNoticeTarget, String> = synchronized(lock) {
        val time = now()
        val allowed = allowed
        // The list is derived from the plan, so an unreadable one is replaced.
        val saved = saved()
        val (due, waiting) = saved?.remaining().orEmpty().partition { it.fireAt <= time }
        // The alarm may be late; a reminder that is still wanted is shown now.
        if (allowed) deliver(due.mapNotNull { current(it, plan) }, time)
        // The next update removes what could not be listed now; the reservations do not depend on it.
        runCatching { removeOutdated(plan, allowed) }
        val held = if (allowed) waiting.filter { keepsUnread(it.identifier, it.classScope, plan) } else emptyList()
        val desired = if (allowed) plan.desired.filter { it.canReserve(time) }.map(::CountdownReservation) else emptyList()
        val reservations = ordered((held + desired).distinctBy { it.identifier })
        val confirmed = try {
            // Set the alarm in any case: the system drops it when the user force-stops the app.
            if (reservations == saved?.reservations) arm(reservations)
            else save(reservations, saved, waiting)
            true
        } catch (_: Exception) {
            false
        }
        plan.cards.filterValues { it.preferences.notifications }.mapValues { (target, card) ->
            if (!confirmed) tr("通知の予約状況を確認できません。")
            else status(card, reservations.count { it.target == target }, allowed, plan.keptClassScope != null, held.isNotEmpty())
        }
    }

    private fun status(card: CountdownCard, count: Int, allowed: Boolean, keepsClass: Boolean, held: Boolean): String = when {
        !allowed -> tr("端末で通知が許可されていません。")
        card.availability == CountdownAvailability.loading && keepsClass -> tr("資料の読み込み後に予約を確認します。")
        card.dates == null && held -> tr("前に予約した通知を残しています。")
        card.dates == null || !card.availability.usesSavedDates -> tr("通知する日程がありません。")
        count == 0 -> tr("これからの通知日時はありません。")
        else -> tr("%lld件予約済み", count)
    }

    /** Whether a reminder of the automatic exam stays although the exam dates cannot be read now. */
    private fun keepsUnread(identifier: String, classScope: String?, plan: CountdownNoticePlan): Boolean {
        if (plan.keepsSchoolExams) return CountdownNotice.keepsSchoolExam(identifier, plan.activeReminderKeys)
        val scope = plan.keptClassScope ?: return false
        return CountdownNotice.keepsClassExam(identifier, classScope, scope, plan.activeReminderKeys, acceptsLegacy = false)
    }

    /** A reminder whose time has passed, as the plan has it now; null when it no longer belongs to the plan. */
    private fun current(reservation: CountdownReservation, plan: CountdownNoticePlan): CountdownReservation? =
        if (keepsUnread(reservation.identifier, reservation.classScope, plan)) reservation
        else deliverable(plan).firstOrNull { it.identifier == reservation.identifier && it.revision == reservation.revision }

    private fun deliverable(plan: CountdownNoticePlan): List<CountdownReservation> = plan.cards.values
        .filter { it.preferences.notifications && it.availability.usesSavedDates }
        .flatMap { card -> card.preferences.reminders.mapNotNull { CountdownNotice.notice(card, it) } }
        .map(::CountdownReservation)

    /** A reminder that was already shown stays while its card and time are unchanged. */
    private fun removeOutdated(plan: CountdownNoticePlan, allowed: Boolean) {
        val current = deliverable(plan).associateBy { it.identifier }
        val outdated = shown().filter { it.startsWith(CountdownNotice.prefix) }.filter { identifier ->
            val revisions = delivery.shownRevisions(identifier)
            val holds = keepsUnread(identifier, revisions.firstOrNull()?.substringAfterLast('\n'), plan)
            !allowed || !holds && current[identifier]?.revision !in revisions
        }
        delivery.remove(outdated)
    }

    /** For the alarm, a restart, an app update and a changed clock: shows what is due and sets the next alarm. */
    fun deliverDue() = synchronized(lock) {
        // An unreadable list is rebuilt by the next update of the countdown.
        val existing = saved() ?: return@synchronized
        val time = now()
        val (due, waiting) = existing.remaining().partition { it.fireAt <= time }
        if (waiting.size == existing.reservations.size) return@synchronized arm(waiting)
        try {
            if (allowed) deliver(due, time)
            save(waiting, existing, waiting)
        } finally {
            if (due.isNotEmpty()) mutableDeliveries.update { it + 1 }
        }
    }

    private fun deliver(due: List<CountdownReservation>, time: Instant) = due
        .filter { it.expiresAt == null || time < it.expiresAt }
        .forEach { reservation ->
            val shown = runCatching { delivery.shownRevisions(reservation.identifier) }.getOrNull()
            if (reservation.revision in shown.orEmpty()) return@forEach
            val title = if (reservation.classScope != null) CountdownExamMode.selectedClass.label else reservation.title
            runCatching {
                delivery.send(
                    NotificationContent(
                        reservation.identifier, NotificationCategory.countdown, title,
                        reservation.caveat?.notificationText ?: tr("カウントダウンを確認してください。"),
                        reservation.revision,
                        mapOf("countdownID" to reservation.target.id.toString(), "targetKey" to reservation.target.key),
                    ),
                )
            }
        }

    /** Withdraws the reservations and shown reminders of registrations that were deleted or turned off. */
    fun remove(matching: (CountdownNoticeTarget) -> Boolean): Boolean = change(removeShown = true) { matching(it.target) }

    /** Withdraws the reminders that come from school documents. */
    fun expirePrivate(): Boolean {
        val removed = change(removeShown = false) { it.isPrivate }
        delivery.remove(shown().filter { it.startsWith(CountdownNotice.privatePrefix) })
        return removed
    }

    /** Cancels every reservation without the settings, for example while they cannot be read. */
    fun removeAll(): Boolean = synchronized(lock) {
        try {
            save(emptyList())
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun change(removeShown: Boolean, removes: (CountdownReservation) -> Boolean): Boolean = synchronized(lock) {
        val existing = saved() ?: return@synchronized removeAll()
        val kept = existing.remaining().filterNot(removes)
        if (removeShown) delivery.remove(existing.reservations.filter(removes).map { it.identifier })
        if (kept.size == existing.reservations.size) return@synchronized true
        try {
            save(kept)
            true
        } catch (_: Exception) {
            false
        }
    }

    companion object {
        private const val RECEIPT_BYTES = 96
        internal const val RESERVATIONS = "countdown/reservations"

        /** The receiver can run while the app updates the same list. */
        private val lock = Any()
    }
}
