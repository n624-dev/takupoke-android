package jp.n624.takupoke.core.events

import jp.n624.takupoke.core.countdown.CountdownAnnouncementCoverage
import jp.n624.takupoke.core.countdown.CountdownAvailability
import java.time.Duration
import java.time.Instant

data class CountdownSourceEvidence(val availability: CountdownAvailability, val freshUntil: Instant?)

fun SchoolEventsModel.countdownSourceState(year: Int, at: Instant): CountdownAvailability =
    countdownSourceEvidence(year, at).availability

/** Whether the saved year is confirmed against the school's PDF, and until when that confirmation holds. */
fun SchoolEventsModel.countdownSourceEvidence(year: Int, at: Instant): CountdownSourceEvidence {
    val cached = saved[year]?.let { current -> sourceStatuses[year]?.takeIf { it.matches(current) } }
    val observation = cached?.successfulResponse
    val time = SchoolEventsSourceStatus.date(observation?.lastSuccessAt)
    if (cached == null || observation == null || time == null || time > cached.receivedAt) return unconfirmed(year)
    if (observation.lastSuccessfulStatus == SchoolEventsSourceStatus.Status.sourceDiffers) {
        return CountdownSourceEvidence(CountdownAvailability.sourceDifference, null)
    }
    val freshUntil = time + Duration.ofHours(24)
    if (hasTargetMismatch(year) || observation.lastSuccessfulStatus != SchoolEventsSourceStatus.Status.matched ||
        cached.response.stale || at < time || at >= freshUntil
    ) return unconfirmed(year)
    return CountdownSourceEvidence(CountdownAvailability.available, freshUntil)
}

private fun SchoolEventsModel.unconfirmed(year: Int): CountdownSourceEvidence {
    val checking = isCheckingSource(year) ||
        sourcePresentation(year)?.evidence == SchoolEventsSourcePresentation.Evidence.checking
    val availability = when {
        checking -> CountdownAvailability.sourceChecking
        sourceErrors[year] != null -> CountdownAvailability.sourceCheckFailed
        else -> CountdownAvailability.sourcePending
    }
    return CountdownSourceEvidence(availability, null)
}

fun SchoolEventsModel.countdownAnnouncementCoverage(year: Int): CountdownAnnouncementCoverage = when {
    isCheckingBody(year) || !ready && !failed -> CountdownAnnouncementCoverage.checking
    year in failedCacheYears || didFailBodyCheck(year) || !ready -> CountdownAnnouncementCoverage.unavailable
    else -> CountdownAnnouncementCoverage.missing
}
