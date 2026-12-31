package jp.n624.takupoke.core.countdown

import java.time.Instant
import java.util.UUID
import jp.n624.takupoke.core.common.addingDays
import jp.n624.takupoke.core.common.dateInJapan
import jp.n624.takupoke.core.common.schoolDate
import kotlinx.serialization.Serializable

@Serializable
data class CountdownNoticeTarget(@Serializable(with = UuidSerializer::class) val id: UUID, val key: String)

data class CountdownNotice(
    val identifier: String,
    val target: CountdownNoticeTarget,
    val title: String,
    val fireAt: Instant,
    val classScope: String?,
    val caveat: CountdownCaveat? = null,
    /** A reminder that the device could not deliver in time is dropped from this moment on. */
    val expiresAt: Instant? = null,
) {
    val targetID: UUID get() = target.id
    val targetKey: String get() = target.key

    fun canReserve(at: Instant): Boolean = fireAt > at

    companion object {
        const val prefix = "takupoke.countdown."
        const val privatePrefix = prefix + "private."

        fun identifier(target: CountdownNoticeTarget, isPrivate: Boolean, reminder: CountdownReminder): String {
            val scope = if (isPrivate) privatePrefix else prefix + "personal."
            val identity = if (target.id == CountdownAutomatic.identity) "${target.id}.${target.key}" else target.id.toString()
            return "$scope$identity.${reminder.key}"
        }

        /** Whether a reservation for an exam of the selected class stays although its date cannot be read now. */
        fun keepsClassExam(
            identifier: String,
            storedScope: String?,
            currentScope: String,
            activeReminderKeys: Set<String>,
            acceptsLegacy: Boolean,
        ): Boolean {
            if (!identifier.startsWith("$privatePrefix${CountdownAutomatic.identity}.")) return false
            if (identifier.substringAfterLast('.') !in activeReminderKeys) return false
            return storedScope?.let { it == currentScope } ?: acceptsLegacy
        }

        fun keepsSchoolExam(identifier: String, activeReminderKeys: Set<String>): Boolean =
            identifier.startsWith("${prefix}personal.${CountdownAutomatic.identity}.") &&
                identifier.substringAfterLast('.') in activeReminderKeys

        /** Targets are unique within a plan. A change of only the availability also requires a new card. */
        fun matchesIndex(index: Map<CountdownNoticeTarget, CountdownCard>, cards: List<CountdownCard>): Boolean =
            index.size == cards.size && cards.all { index[it.noticeTarget] == it }

        fun planned(cards: List<CountdownCard>, at: Instant): List<CountdownNotice> =
            cards.filter { canPlan(it, at) }.flatMap { card ->
                card.preferences.reminders.mapNotNull { notice(card, it) }
                    .filter { it.fireAt > at && (card.expiry == null || it.fireAt < card.expiry) }
            }.sortedWith(compareBy<CountdownNotice> { it.fireAt }.thenBy { it.identifier })

        private fun canPlan(card: CountdownCard, now: Instant): Boolean =
            card.preferences.notifications && card.availability.usesSavedDates && card.dates != null &&
                (card.expiry == null || now < card.expiry) &&
                card.dates.phase(now.schoolDate) != CountdownPhase.Finished

        /** The notice of one reminder, whether or not its time has passed. */
        fun notice(card: CountdownCard, reminder: CountdownReminder): CountdownNotice? {
            val dates = card.dates ?: return null
            val fireAt = reminder.fireDate(dates.start) ?: return null
            val expiresAt = listOfNotNull(dates.end.addingDays(1).dateInJapan(), card.expiry).minOrNull()
            return CountdownNotice(
                identifier(card.noticeTarget, card.isPrivate, reminder), card.noticeTarget, card.title, fireAt,
                card.classScope, card.caveat, expiresAt,
            )
        }
    }
}
