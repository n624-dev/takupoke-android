package jp.n624.takupoke.core.events

import jp.n624.takupoke.core.countdown.CountdownAnnouncementCoverage
import jp.n624.takupoke.core.countdown.CountdownAvailability
import java.time.Duration
import java.time.Instant

/** Whether the saved year is confirmed against the school's PDF. A confirmation holds for a day. */
fun SchoolEventsModel.countdownSourceState(year: Int, at: Instant): CountdownAvailability {
    val cached = saved[year]?.let { current -> sourceStatuses[year]?.takeIf { it.matches(current) } }
    val observation = cached?.successfulResponse
    val time = SchoolEventsSourceStatus.date(observation?.lastSuccessAt)
    if (cached == null || observation == null || time == null || time > cached.receivedAt) return unconfirmed(year)
    if (observation.lastSuccessfulStatus == SchoolEventsSourceStatus.Status.sourceDiffers) {
        return CountdownAvailability.sourceDifference
    }
    if (hasTargetMismatch(year) || observation.lastSuccessfulStatus != SchoolEventsSourceStatus.Status.matched ||
        cached.response.stale || at < time || at >= time + Duration.ofHours(24)
    ) return unconfirmed(year)
    return CountdownAvailability.available
}

private fun SchoolEventsModel.unconfirmed(year: Int): CountdownAvailability {
    val checking = isCheckingSource(year) ||
        sourcePresentation(year)?.evidence == SchoolEventsSourcePresentation.Evidence.checking
    return when {
        checking -> CountdownAvailability.sourceChecking
        sourceErrors[year] != null -> CountdownAvailability.sourceCheckFailed
        else -> CountdownAvailability.sourcePending
    }
}

fun SchoolEventsModel.countdownAnnouncementCoverage(year: Int): CountdownAnnouncementCoverage = when {
    isCheckingBody(year) || !ready && !failed -> CountdownAnnouncementCoverage.checking
    year in failedCacheYears || didFailBodyCheck(year) || !ready -> CountdownAnnouncementCoverage.unavailable
    else -> CountdownAnnouncementCoverage.missing
}
