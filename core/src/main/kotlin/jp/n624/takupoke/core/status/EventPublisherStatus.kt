package jp.n624.takupoke.core.status

import java.time.Instant
import jp.n624.takupoke.core.common.storageJson
import jp.n624.takupoke.core.events.SchoolEventsFormat
import jp.n624.takupoke.core.events.SchoolEventsSourcePresentation
import jp.n624.takupoke.core.events.SchoolEventsSourceStatus.SourceLink
import jp.n624.takupoke.core.l10n.tr
import kotlinx.serialization.Serializable

/** What the publisher said about each edition of the School Events. Every change returns a new value. */
class EventPublisherStatus private constructor(
    private val resolutions: Map<Edition, Resolution>,
    private val observations: Map<Edition, Observation>,
) {
    @Serializable
    private data class Edition(val year: Int, val format: String)

    private data class Resolution(val comparedAt: Instant, val waiting: Boolean)

    @Serializable
    data class Observation(val version: FunctionalStatusSnapshot.EventVersion, val observedAt: StatusDate)

    @Serializable
    private data class Archived(val edition: Edition, val observation: Observation)

    /**
     * The version observations are evidence about one edition at the time they were seen. They are
     * kept across launches, so the short validity of the service information alone does not erase
     * them (#237 ch.7). A missing or damaged archive restores nothing.
     */
    constructor(archive: String? = null) : this(emptyMap(), restored(archive))

    val archive: String
        get() = storageJson.encodeToString(
            observations.map { Archived(it.key, it.value) }.sortedByDescending { it.observation.observedAt }.take(ARCHIVE_LIMIT),
        )

    fun accept(snapshot: FunctionalStatusSnapshot, at: Instant): EventPublisherStatus {
        val events = snapshot.data?.events ?: return this
        val nextObservations = observations.toMutableMap()
        val nextResolutions = resolutions.toMutableMap()
        for (edition in events.versions.map { Edition(it.schoolYear, it.format) }.toSet()) {
            if (edition.year !in schoolYears || SchoolEventsFormat.entries.none { it.name == edition.format }) continue
            val version = snapshot.eventVersion(edition.year, edition.format, at) ?: continue
            val previous = observations[edition]
            if (previous != null) {
                if (events.checkedAt < previous.observedAt) continue
                val contradicts = version.dataVersion != previous.version.dataVersion
                if (events.checkedAt == previous.observedAt && contradicts) continue
            }
            nextObservations[edition] = Observation(version, events.checkedAt)
            val compared = version.sourceCheckedAt ?: continue
            if (compared > at || compared < (resolutions[edition]?.comparedAt ?: Instant.MIN)) continue
            val reviewed = version.reviewState == "reviewed" && version.reviewCheckedAt != null && version.reviewCheckedAt <= at
            when {
                version.sourceState == "source_differs" -> nextResolutions[edition] = Resolution(compared, waiting = true)
                version.sourceState == "matched" && reviewed -> nextResolutions[edition] = Resolution(compared, waiting = false)
            }
        }
        return EventPublisherStatus(nextResolutions, nextObservations)
    }

    fun observation(year: Int, format: String): Observation? = observations[Edition(year, format)]

    fun isWaiting(year: Int, format: String, earlierDifference: Instant? = null): Boolean {
        val resolution = resolutions[Edition(year, format)]
        if (earlierDifference != null && (resolution == null || resolution.comparedAt < earlierDifference)) return true
        return resolution?.waiting == true
    }

    fun presentation(
        year: Int, format: String, online: FunctionalStatusSnapshot.EventVersion?,
        previous: SchoolEventsSourcePresentation?, at: Instant,
    ): SchoolEventsSourcePresentation? {
        // The server compares no PDF for this year any more, so an earlier difference is not awaited.
        if (previous != null && previous.comparisonEnded) return previous
        val difference = if (previous?.updateWaiting == true) previous.lastSuccessAt else null
        if (isWaiting(year, format, difference)) {
            if (previous != null && previous.updateWaiting) return previous
            val message = tr("学校の元PDFと配信データに差異があるため、配信元の更新待ちです。")
            val link = previous?.sourceLink ?: SourceLink.Unspecified
            return SchoolEventsSourcePresentation(
                message = message, warningMessage = message, lastSuccessfulMessage = null,
                lastSuccessAt = online?.sourceCheckedAt, receivedAt = null,
                evidence = SchoolEventsSourcePresentation.Evidence.differs, updateWaiting = true,
                officialSourceURL = link.url(year), sourceLink = link,
            )
        }
        val applicable = previous?.takeUnless { it.updateWaiting }
        val checked = online?.sourceCheckedAt
        if (online?.sourceState == "matched" && checked != null && checked <= at &&
            checked >= (applicable?.lastSuccessAt ?: Instant.MIN)
        ) {
            return SchoolEventsSourcePresentation(
                message = tr("学校の元PDFと配信データの内容は一致しています。"), warningMessage = null,
                lastSuccessfulMessage = null, lastSuccessAt = checked, receivedAt = null,
                evidence = SchoolEventsSourcePresentation.Evidence.matched,
            )
        }
        return applicable
    }

    companion object {
        /** Kept editions; the oldest observations beyond this are dropped. */
        const val ARCHIVE_LIMIT = 8
        private val schoolYears = 1900..9998

        private fun restored(archive: String?): Map<Edition, Observation> {
            if (archive == null) return emptyMap()
            val records = try {
                storageJson.decodeFromString<List<Archived>>(archive)
            } catch (_: IllegalArgumentException) { // includes SerializationException
                return emptyMap()
            }
            return records.take(ARCHIVE_LIMIT).filter { it.edition.year in schoolYears }.associate { it.edition to it.observation }
        }
    }
}
