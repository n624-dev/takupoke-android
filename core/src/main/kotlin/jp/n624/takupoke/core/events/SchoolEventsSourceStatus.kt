package jp.n624.takupoke.core.events

import jp.n624.takupoke.core.l10n.tr
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.URI
import java.net.URISyntaxException
import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime

/** Advisory metadata only. Neither the observed hash nor this response can replace adopted events. */
data class SchoolEventsSourceStatus(
    val version: String,
    val schoolYear: Int,
    val dataVersion: String,
    val adoptedSourcePdfSha256: String,
    val status: Status,
    val lastSuccessfulStatus: Status?,
    val lastSuccessAt: String?,
    val lastAttemptAt: String?,
    val nextAttemptAt: String?,
    val checking: Boolean,
    val stale: Boolean,
    val sourceLink: SourceLink = SourceLink.Unspecified,
) {
    enum class Status(val rawValue: String) {
        matched("matched"), sourceDiffers("source_differs"), unavailable("unavailable"), unknown("unknown")
    }

    /** The school's PDF has the same URL every year, so only the server knows which year's PDF it holds now. */
    sealed interface SourceLink {
        /** A response saved before the server sent the field, or no response at all. */
        data object Unspecified : SourceLink

        /** The server compares no PDF for this year, for example after the school replaced it. */
        data object Ended : SourceLink

        data class Address(val value: String) : SourceLink

        fun url(year: Int): String? = when (this) {
            Unspecified -> if (year == 2026) "https://$officialHost/school_affairs/event/calender.pdf" else null
            Ended -> null
            is Address -> officialURL(value)
        }

        companion object {
            private const val officialHost = "www.kagawa-nct.ac.jp"

            /** Only HTTPS pages on the school's own site are opened. */
            private fun officialURL(value: String): String? {
                if (value.length > 2_048 || !value.all { it.code in 33..126 && it != '\\' }) return null
                val uri = try {
                    URI(value)
                } catch (_: URISyntaxException) {
                    return null
                }
                val official = uri.scheme.equals("https", ignoreCase = true) &&
                    uri.host.equals(officialHost, ignoreCase = true) && uri.rawUserInfo == null &&
                    (uri.port == -1 || uri.port == 443)
                return if (official) value else null
            }
        }
    }

    fun isValid(year: Int): Boolean {
        val times = listOf(lastSuccessAt, lastAttemptAt, nextAttemptAt)
        if (version != "v1" || schoolYear != year || year !in 1900..9998 ||
            !isDataVersion(dataVersion) || !isHash(adoptedSourcePdfSha256) ||
            times.any { it != null && date(it) == null } ||
            (lastSuccessfulStatus == null) != (lastSuccessAt == null) ||
            lastSuccessfulStatus != null && !lastSuccessfulStatus.isObservation
        ) return false
        return !status.isObservation || lastSuccessfulStatus == status && lastSuccessAt != null
    }

    fun matches(saved: SavedSchoolEvents): Boolean =
        schoolYear == saved.payload.schoolYear && adoptedSourcePdfSha256 == saved.payload.sourcePdfSha256 &&
            dataVersion == saved.dataVersion

    fun encoded(): ByteArray = EventsJson.encode(toJson())

    internal fun toJson(): JsonObject = buildJsonObject {
        put("version", version)
        put("schoolYear", schoolYear)
        put("dataVersion", dataVersion)
        put("adoptedSourcePdfSha256", adoptedSourcePdfSha256)
        put("status", status.rawValue)
        lastSuccessfulStatus?.let { put("lastSuccessfulStatus", it.rawValue) }
        lastSuccessAt?.let { put("lastSuccessAt", it) }
        lastAttemptAt?.let { put("lastAttemptAt", it) }
        nextAttemptAt?.let { put("nextAttemptAt", it) }
        put("checking", checking)
        put("stale", stale)
        when (sourceLink) {
            SourceLink.Unspecified -> Unit
            SourceLink.Ended -> put("sourceUrl", JsonNull)
            is SourceLink.Address -> put("sourceUrl", sourceLink.value)
        }
    }

    companion object {
        const val maximumBytes = 16_384

        private val hash = Regex("[0-9a-f]{64}")

        fun isHash(value: String): Boolean = hash.matches(value)

        fun isDataVersion(value: String): Boolean = value.startsWith("sha256-") && isHash(value.removePrefix("sha256-"))

        private val internetTime =
            Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(\\.[0-9]+)?(Z|[+-][0-9]{2}:[0-9]{2})")

        fun date(value: String?): Instant? {
            if (value == null || value.length > 40 || !internetTime.matches(value)) return null
            return try {
                OffsetDateTime.parse(value).toInstant()
            } catch (_: DateTimeException) {
                null
            }
        }

        fun decode(data: ByteArray, year: Int): SchoolEventsSourceStatus {
            if (data.size > maximumBytes) throw SchoolEventsError.InvalidResponse()
            val result = try {
                fromJson(EventsJson.parse(data))
            } catch (_: EventsJson.Malformed) {
                throw SchoolEventsError.InvalidResponse()
            }
            if (!result.isValid(year)) throw SchoolEventsError.InvalidResponse()
            return result
        }

        internal fun fromJson(value: JsonObject) = SchoolEventsSourceStatus(
            version = EventsJson.string(value["version"]),
            schoolYear = EventsJson.int(value["schoolYear"]),
            dataVersion = EventsJson.string(value["dataVersion"]),
            adoptedSourcePdfSha256 = EventsJson.string(value["adoptedSourcePdfSha256"]),
            status = status(EventsJson.string(value["status"])),
            lastSuccessfulStatus = EventsJson.optional(value["lastSuccessfulStatus"]) { status(EventsJson.string(it)) },
            lastSuccessAt = EventsJson.optional(value["lastSuccessAt"], EventsJson::string),
            lastAttemptAt = EventsJson.optional(value["lastAttemptAt"], EventsJson::string),
            nextAttemptAt = EventsJson.optional(value["nextAttemptAt"], EventsJson::string),
            checking = EventsJson.boolean(value["checking"]),
            stale = EventsJson.boolean(value["stale"]),
            // A missing key and null have different meanings.
            sourceLink = when (val link = value["sourceUrl"]) {
                null -> SourceLink.Unspecified
                JsonNull -> SourceLink.Ended
                else -> SourceLink.Address(EventsJson.string(link))
            },
        )

        private fun status(rawValue: String) =
            Status.entries.firstOrNull { it.rawValue == rawValue } ?: throw EventsJson.Malformed("Unknown status")
    }
}

/** The PDF was really compared, with either result. */
internal val SchoolEventsSourceStatus.Status.isObservation: Boolean
    get() = this == SchoolEventsSourceStatus.Status.matched || this == SchoolEventsSourceStatus.Status.sourceDiffers

data class SchoolEventsSourceTarget(
    val year: Int,
    val hash: String,
    val version: String?,
    /** Null means v1. */
    val format: SchoolEventsFormat?,
) {
    constructor(saved: SavedSchoolEvents) : this(
        saved.payload.schoolYear, saved.payload.sourcePdfSha256, saved.dataVersion,
        SchoolEventsFormat.v2.takeIf { saved.payload.format == it },
    )

    fun isValid(year: Int): Boolean =
        this.year == year && year in 1900..9998 && SchoolEventsSourceStatus.isHash(hash) &&
            (version == null || SchoolEventsSourceStatus.isDataVersion(version))

    internal fun toJson(): JsonObject = buildJsonObject {
        put("year", year)
        put("hash", hash)
        version?.let { put("version", it) }
        format?.let { put("format", it.name) }
    }

    companion object {
        internal fun fromJson(value: JsonObject) = SchoolEventsSourceTarget(
            EventsJson.int(value["year"]), EventsJson.string(value["hash"]),
            EventsJson.optional(value["version"], EventsJson::string),
            EventsJson.optional(value["format"], ::formatOf),
        )

        internal fun formatOf(value: JsonElement): SchoolEventsFormat {
            val name = EventsJson.string(value)
            return SchoolEventsFormat.entries.firstOrNull { it.name == name } ?: throw EventsJson.Malformed("Unknown format")
        }
    }
}

data class SchoolEventsRetry(
    val consecutiveFailures: Int = 0,
    val firstFailureAt: Instant? = null,
    val lastAttemptAt: Instant? = null,
    val retryAt: Instant? = null,
) {
    fun failed(at: Instant): SchoolEventsRetry {
        val failures = minOf(consecutiveFailures + 1, 3)
        return SchoolEventsRetry(
            failures, if (firstFailureAt == null || firstFailureAt > at) at else firstFailureAt, at, at + intervals[failures - 1],
        )
    }

    fun adjustedClock(at: Instant): SchoolEventsRetry {
        if (lastAttemptAt == null || lastAttemptAt <= at) return this
        return copy(
            firstFailureAt = firstFailureAt?.let { minOf(it, at) },
            lastAttemptAt = at,
            retryAt = retryAt?.let { at + maxOf(Duration.ZERO, Duration.between(lastAttemptAt, it)) },
        )
    }

    val isValid: Boolean
        get() {
            if (consecutiveFailures == 0) return firstFailureAt == null && lastAttemptAt == null && retryAt == null
            if (consecutiveFailures !in 1..3 || firstFailureAt == null || lastAttemptAt == null || retryAt == null) return false
            return firstFailureAt <= lastAttemptAt && Duration.between(lastAttemptAt, retryAt) == intervals[consecutiveFailures - 1]
        }

    internal fun toJson(): JsonObject = buildJsonObject {
        put("consecutiveFailures", consecutiveFailures)
        firstFailureAt?.let { put("firstFailureAt", it.toString()) }
        lastAttemptAt?.let { put("lastAttemptAt", it.toString()) }
        retryAt?.let { put("retryAt", it.toString()) }
    }

    companion object {
        private val intervals = listOf(15L, 30L, 60L).map(Duration::ofMinutes)

        internal fun fromJson(value: JsonObject) = SchoolEventsRetry(
            EventsJson.int(value["consecutiveFailures"]),
            EventsJson.optional(value["firstFailureAt"], EventsJson::instant),
            EventsJson.optional(value["lastAttemptAt"], EventsJson::instant),
            EventsJson.optional(value["retryAt"], EventsJson::instant),
        )
    }
}

/**
 * When to check next. The events and the source status can still be read when this separately stored
 * file is missing or damaged.
 */
data class SchoolEventsRefreshState(
    val target: SchoolEventsSourceTarget,
    val requestedBodyFormat: SchoolEventsFormat,
    val body: SchoolEventsRetry = SchoolEventsRetry(),
    val source: SchoolEventsRetry = SchoolEventsRetry(),
    val followUpAt: Instant? = null,
    val followUpsRemaining: Int? = null,
    val deferredReconciliation: Boolean = false,
    val targetMismatch: Boolean = false,
    val differenceCheckedAt: Instant? = null,
) {
    fun isValid(year: Int): Boolean =
        target.isValid(year) && body.isValid && source.isValid && (followUpsRemaining == null || followUpsRemaining in 0..3)

    fun adjustedClock(at: Instant): SchoolEventsRefreshState = copy(
        body = body.adjustedClock(at),
        source = source.adjustedClock(at),
        followUpAt = followUpAt?.let { minOf(it, at + followUpInterval) },
    )

    fun withoutFollowUp() = copy(followUpAt = null, followUpsRemaining = null)

    internal fun toJson(): JsonObject = buildJsonObject {
        put("target", target.toJson())
        put("requestedBodyFormat", requestedBodyFormat.name)
        put("body", body.toJson())
        put("source", source.toJson())
        followUpAt?.let { put("followUpAt", it.toString()) }
        followUpsRemaining?.let { put("followUpsRemaining", it) }
        put("deferredReconciliation", deferredReconciliation)
        put("targetMismatch", targetMismatch)
        differenceCheckedAt?.let { put("differenceCheckedAt", it.toString()) }
    }

    companion object {
        internal val followUpInterval: Duration = Duration.ofSeconds(60)

        internal fun fromJson(value: JsonObject) = SchoolEventsRefreshState(
            target = SchoolEventsSourceTarget.fromJson(EventsJson.objectOf(value["target"])),
            requestedBodyFormat = SchoolEventsSourceTarget.formatOf(
                value["requestedBodyFormat"] ?: throw EventsJson.Malformed("Missing format"),
            ),
            body = SchoolEventsRetry.fromJson(EventsJson.objectOf(value["body"])),
            source = SchoolEventsRetry.fromJson(EventsJson.objectOf(value["source"])),
            followUpAt = EventsJson.optional(value["followUpAt"], EventsJson::instant),
            followUpsRemaining = EventsJson.optional(value["followUpsRemaining"], EventsJson::int),
            deferredReconciliation = EventsJson.boolean(value["deferredReconciliation"]),
            targetMismatch = EventsJson.boolean(value["targetMismatch"]),
            differenceCheckedAt = EventsJson.optional(value["differenceCheckedAt"], EventsJson::instant),
        )
    }
}

@ConsistentCopyVisibility
data class SavedSchoolEventsSourceStatus private constructor(
    val receivedAt: Instant,
    val response: SchoolEventsSourceStatus,
    val previousSuccess: SchoolEventsSourceStatus?,
    val requestedTarget: SchoolEventsSourceTarget?,
) {
    constructor(
        receivedAt: Instant, response: SchoolEventsSourceStatus,
        requestedTarget: SchoolEventsSourceTarget? = null, previous: SavedSchoolEventsSourceStatus? = null,
    ) : this(receivedAt, response, retainedSuccess(response, requestedTarget, previous), requestedTarget)

    val successfulResponse: SchoolEventsSourceStatus?
        get() = previousSuccess ?: response.takeIf { it.lastSuccessAt != null }

    fun isValid(year: Int): Boolean {
        if (!response.isValid(year) || requestedTarget != null && !requestedTarget.isValid(year)) return false
        return previousSuccess == null || previousSuccess.isValid(year) && previousSuccess.lastSuccessAt != null &&
            previousSuccess.adoptedSourcePdfSha256 == response.adoptedSourcePdfSha256 &&
            previousSuccess.dataVersion == response.dataVersion
    }

    fun isFresh(at: Instant): Boolean = at >= receivedAt && at < receivedAt + lifetime

    internal val lifetime: Duration
        get() = if (response.checking) SchoolEventsRefreshState.followUpInterval else Duration.ofHours(12)

    val nextRegularCheck: Instant
        get() = listOfNotNull(
            receivedAt + Duration.ofHours(12),
            SchoolEventsSourceStatus.date(successfulResponse?.lastSuccessAt)?.plus(Duration.ofHours(24)),
            SchoolEventsSourceStatus.date(response.nextAttemptAt),
        ).min()

    fun matches(saved: SavedSchoolEvents): Boolean =
        requestedTarget.requestFormat == saved.payload.format && response.matches(saved)

    internal fun toJson(): JsonObject = buildJsonObject {
        put("receivedAt", receivedAt.toString())
        put("response", response.toJson())
        previousSuccess?.let { put("previousSuccess", it.toJson()) }
        requestedTarget?.let { put("requestedTarget", it.toJson()) }
    }

    companion object {
        private val SchoolEventsSourceTarget?.requestFormat: SchoolEventsFormat
            get() = this?.format ?: SchoolEventsFormat.v1

        /** The last real comparison, when the new response does not carry it or carries an older one. */
        private fun retainedSuccess(
            response: SchoolEventsSourceStatus, target: SchoolEventsSourceTarget?, previous: SavedSchoolEventsSourceStatus?,
        ): SchoolEventsSourceStatus? {
            if (previous == null) return null
            val candidate = previous.successfulResponse ?: return null
            // A comparison that ended must not keep reporting the last difference it found.
            if (response.sourceLink == SchoolEventsSourceStatus.SourceLink.Ended ||
                previous.requestedTarget.requestFormat != target.requestFormat ||
                candidate.schoolYear != response.schoolYear ||
                candidate.adoptedSourcePdfSha256 != response.adoptedSourcePdfSha256 ||
                candidate.dataVersion != response.dataVersion
            ) return null
            val old = SchoolEventsSourceStatus.date(candidate.lastSuccessAt) ?: return null
            val next = SchoolEventsSourceStatus.date(response.lastSuccessAt) ?: return candidate
            val contradicts = next == old && candidate.lastSuccessfulStatus != response.lastSuccessfulStatus
            return candidate.takeIf { next < old || contradicts }
        }

        internal fun fromJson(value: JsonObject) = SavedSchoolEventsSourceStatus(
            EventsJson.instant(value["receivedAt"]),
            SchoolEventsSourceStatus.fromJson(EventsJson.objectOf(value["response"])),
            EventsJson.optional(value["previousSuccess"]) { SchoolEventsSourceStatus.fromJson(EventsJson.objectOf(it)) },
            EventsJson.optional(value["requestedTarget"]) { SchoolEventsSourceTarget.fromJson(EventsJson.objectOf(it)) },
        )
    }
}

data class SchoolEventsSourcePresentation(
    val message: String,
    val warningMessage: String?,
    val lastSuccessfulMessage: String?,
    val lastSuccessAt: Instant?,
    val receivedAt: Instant?,
    val evidence: Evidence = Evidence.unknown,
    val updateWaiting: Boolean = false,
    val officialSourceURL: String? = null,
    /**
     * Null until a source status for the saved events was received; an ended comparison also applies to
     * later events of its year.
     */
    val sourceLink: SchoolEventsSourceStatus.SourceLink? = null,
) {
    enum class Evidence { unknown, checking, matched, differs }

    val warning: Boolean get() = warningMessage != null
    val comparisonEnded: Boolean get() = sourceLink == SchoolEventsSourceStatus.SourceLink.Ended

    companion object {
        fun make(
            saved: SavedSchoolEvents, cached: SavedSchoolEventsSourceStatus?, error: String?, now: Instant,
            firstFailureAt: Instant? = null, checking: Boolean = false,
        ): SchoolEventsSourcePresentation {
            val ended = SchoolEventsSourceStatus.SourceLink.Ended
            val current = cached?.takeIf { it.matches(saved) }
            val warning = warning(current, now, firstFailureAt)
            if (current == null) {
                // New events for the same year do not bring the ended comparison or its link back.
                val yearEnded = cached != null && cached.response.sourceLink == ended &&
                    cached.response.schoolYear == saved.payload.schoolYear
                val detail = when {
                    cached != null -> tr("APIと保存済み行事の配信版が一致しないため、更新状況は未確認です。")
                    checking -> tr("元PDFの更新状況を確認中です。")
                    else -> tr("元PDFの更新状況は未確認です。")
                }
                return SchoolEventsSourcePresentation(
                    error ?: detail, warning.takeUnless { yearEnded }, null, null, null,
                    evidence = if (checking && error == null) Evidence.checking else Evidence.unknown,
                    sourceLink = ended.takeIf { yearEnded },
                )
            }
            if (current.response.sourceLink == ended) {
                return SchoolEventsSourcePresentation(
                    error ?: tr("この年度は、学校の元PDFとの照合を行っていません。保存済みの行事を表示しています。"),
                    null, null, null, current.receivedAt, sourceLink = ended,
                )
            }
            val successful = current.successfulResponse
            val success = observedAt(current, now)
            return SchoolEventsSourcePresentation(
                message = error ?: message(current, success, now, checking),
                warningMessage = warning,
                lastSuccessfulMessage = if (success == null) null else successful?.lastSuccessfulStatus?.let(::description),
                lastSuccessAt = success,
                receivedAt = current.receivedAt,
                evidence = if (error != null) Evidence.unknown else evidence(current, success, now, checking),
                updateWaiting = successful?.lastSuccessfulStatus == SchoolEventsSourceStatus.Status.sourceDiffers && warning != null,
                officialSourceURL = current.response.sourceLink.url(current.response.schoolYear),
                sourceLink = current.response.sourceLink,
            )
        }

        private fun observedAt(cached: SavedSchoolEventsSourceStatus?, now: Instant): Instant? =
            SchoolEventsSourceStatus.date(cached?.successfulResponse?.lastSuccessAt)?.takeIf { it <= now }

        private fun warning(cached: SavedSchoolEventsSourceStatus?, now: Instant, firstFailureAt: Instant?): String? {
            val successful = cached?.successfulResponse
            val observed = SchoolEventsSourceStatus.date(successful?.lastSuccessAt)
            if (cached != null && successful?.lastSuccessfulStatus == SchoolEventsSourceStatus.Status.sourceDiffers &&
                observed != null && observed <= cached.receivedAt
            ) return description(SchoolEventsSourceStatus.Status.sourceDiffers)
            val since = observedAt(cached, now) ?: firstFailureAt
            if (firstFailureAt == null || since == null || Duration.between(since, now) < Duration.ofHours(48)) return null
            return tr("学校行事の更新確認がしばらくできていません。保存済みの行事を表示しています。")
        }

        private fun isOld(cached: SavedSchoolEventsSourceStatus, success: Instant?, now: Instant): Boolean =
            cached.response.stale || !cached.isFresh(now) || success == null ||
                Duration.between(success, now) >= Duration.ofHours(24)

        private fun message(
            cached: SavedSchoolEventsSourceStatus, success: Instant?, now: Instant, checking: Boolean,
        ): String {
            val value = cached.response
            return when {
                checking -> tr("元PDFの更新状況を確認中です。")
                value.checking && cached.isFresh(now) -> tr("APIが元PDFを確認中です。前回の確認結果を表示しています。")
                value.checking -> tr("前回確認時は元PDFを確認中でした。現在の更新状況は未確認です。")
                value.status == SchoolEventsSourceStatus.Status.unavailable -> tr("APIで元PDFの更新状況を確認できませんでした。")
                value.status == SchoolEventsSourceStatus.Status.unknown -> tr("元PDFの更新状況は未確認です。")
                cached.previousSuccess != null -> tr("APIから以前の確認結果が返りました。現在の更新状況は未確認です。")
                isOld(cached, success, now) -> tr("元PDFの確認結果は古くなっています。現在の更新状況は未確認です。")
                else -> description(value.status)
            }
        }

        private fun evidence(
            cached: SavedSchoolEventsSourceStatus, success: Instant?, now: Instant, checking: Boolean,
        ): Evidence {
            val value = cached.response
            return when {
                checking || value.checking && cached.isFresh(now) -> Evidence.checking
                value.checking || isOld(cached, success, now) || cached.previousSuccess != null -> Evidence.unknown
                value.status == SchoolEventsSourceStatus.Status.matched -> Evidence.matched
                value.status == SchoolEventsSourceStatus.Status.sourceDiffers -> Evidence.differs
                else -> Evidence.unknown
            }
        }

        private fun description(status: SchoolEventsSourceStatus.Status): String = when (status) {
            SchoolEventsSourceStatus.Status.matched -> tr("学校の元PDFと配信データの内容は一致しています。")
            SchoolEventsSourceStatus.Status.sourceDiffers ->
                tr("学校の元PDFと配信データに差異があるため、配信元の更新待ちです。端末で再取得しても解消しません。")
            SchoolEventsSourceStatus.Status.unavailable -> tr("更新状況を確認できません。")
            SchoolEventsSourceStatus.Status.unknown -> tr("未確認です。")
        }
    }
}
