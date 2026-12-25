package jp.n624.takupoke.core.events

import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.status.ServiceStatusState
import jp.n624.takupoke.core.status.StatusPresentation
import java.time.Instant

/** The source state of a saved year, together with what the service status knows about the published version. */
fun ServiceStatusState.eventsPresentation(
    events: SchoolEventsModel, year: Int, at: Instant = Instant.now(),
): SchoolEventsSourcePresentation? {
    val format = events.saved[year]?.payload?.format ?: SchoolEventsFormat.v2
    return eventsPresentation(year, format.name, events.sourcePresentation(year), at)
}

data class SchoolEventsWarning(val year: Int, val message: String, val updateWaiting: Boolean)

fun ServiceStatusState.eventSourceWarnings(events: SchoolEventsModel, at: Instant = Instant.now()): List<SchoolEventsWarning> =
    events.saved.keys.sorted().mapNotNull { year ->
        val status = eventsPresentation(events, year, at)
        status?.warningMessage?.let { SchoolEventsWarning(year, it, status.updateWaiting) }
    }

/** The school year typed by the user: empty means the current one, null is an invalid text. */
fun selectedEventsYear(text: String, currentYear: Int): Int? {
    val value = text.trim()
    if (value.isEmpty()) return currentYear
    if (value.length != 4 || value.any { it !in '0'..'9' }) return null
    return value.toInt().takeIf { it in 1900..9998 }
}

/**
 * The answer of a manual check. A comparison by the publisher that is still going on, or a wait for the
 * publisher, is said with it instead of being reported as done.
 */
fun eventsCheckResult(message: String, source: SchoolEventsSourcePresentation?): StatusPresentation = when {
    source?.updateWaiting == true -> StatusPresentation(
        tr("%1\$@%2\$@", message, tr("学校行事は配信元の更新待ちです。")), StatusPresentation.Tone.attention,
    )
    source?.evidence == SchoolEventsSourcePresentation.Evidence.checking ->
        StatusPresentation(tr("%1\$@%2\$@", message, tr("元PDFは配信元で確認中です。")), StatusPresentation.Tone.good)
    else -> StatusPresentation(message, StatusPresentation.Tone.good)
}
