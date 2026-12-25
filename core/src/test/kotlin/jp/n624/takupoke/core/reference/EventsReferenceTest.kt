package jp.n624.takupoke.core.reference

import java.time.Instant
import jp.n624.takupoke.core.events.SavedSchoolEvents
import jp.n624.takupoke.core.events.SavedSchoolEventsSourceStatus
import jp.n624.takupoke.core.events.SchoolEventsError
import jp.n624.takupoke.core.events.SchoolEventsPayload
import jp.n624.takupoke.core.events.SchoolEventsSourcePresentation
import jp.n624.takupoke.core.events.SchoolEventsSourcePresentation.Evidence
import jp.n624.takupoke.core.events.SchoolEventsSourceStatus.SourceLink
import jp.n624.takupoke.core.events.projectedEvents
import jp.n624.takupoke.core.status.EventPublisherStatus
import jp.n624.takupoke.core.status.FunctionalStatusSnapshot
import jp.n624.takupoke.core.status.MonitoredService
import kotlin.test.Test
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/** What is shown about the school's PDF, the publisher's own evidence, and the weekday instruction of an event. */
class EventsReferenceTest {
    private val reference = Reference.load("eventSource").jsonObject
    private val now = Instant.ofEpochSecond(1_964_000_000)
    private val version = "sha256-" + "b".repeat(64)

    @Test
    fun sourceChecksOnThisDeviceMatchIos() {
        val comparison = Comparison("events device")
        for ((index, case) in cases("device").withIndex()) comparison.case("device $index", case.getValue("expected")) {
            val payload = SchoolEventsPayload("v1", case.int("year"), "a".repeat(64), null, emptyList<SchoolEventsPayload.Event>())
            val saved = SavedSchoolEvents(now, payload, apiETag = null, responseDataVersion = version)
            val cached = case["response"].orNull()?.let { response ->
                val received = JsonPrimitive(requireNotNull(case.instant("received")).toString())
                SavedSchoolEventsSourceStatus.fromJson(
                    JsonObject(mapOf("receivedAt" to received, "response" to response, "previousSuccess" to case.getValue("previous"))),
                )
            }
            json(
                SchoolEventsSourcePresentation.make(
                    saved, cached, "元PDFの更新状況を確認できませんでした。".takeIf { case.flag("failed") }, now,
                    firstFailureAt = case.instant("first"), checking = case.flag("checking"),
                ),
            )
        }
        comparison.finish(minimumCases = 600)
    }

    @Test
    fun publisherEvidenceMatchesIos() {
        val comparison = Comparison("events publisher")
        val years = listOf(2026, 2032)
        for ((index, case) in cases("publisher").withIndex()) {
            var status = EventPublisherStatus()
            for ((number, step) in case.getValue("steps").objects().withIndex()) {
                val at = requireNotNull(step.instant("at"))
                val expected = JsonObject(step.filterKeys { it in setOf("shown", "recorded", "restored") })
                comparison.case("publisher $index.$number", expected) {
                    val snapshot = FunctionalStatusSnapshot.decode(step.getValue("status").toString().encodeToByteArray(), MonitoredService.api)
                    status = status.accept(snapshot, at)
                    val previous = previous(step)
                    val restored = EventPublisherStatus(status.archive)
                    mapOf(
                        "shown" to years.map { year ->
                            status.presentation(year, "v2", snapshot.eventVersion(year, "v2", at), previous, at)?.let(::json)
                        },
                        "recorded" to years.map { status.observation(it, "v2")?.version?.dataVersion },
                        "restored" to years.map { restored.observation(it, "v2")?.version?.dataVersion },
                    )
                }
            }
        }
        comparison.finish(minimumCases = 480)
    }

    @Test
    fun weekdayInstructionsMatchIos() {
        val comparison = Comparison("events instructions")
        for (case in cases("instructions")) {
            val body = case.obj("body")
            val event = body.getValue("events").objects().first()
            val id = "${body.text("version")} ${event.text("title")} ${event.text("tag")} ${event["timetable"]}"
            comparison.case(id, case["weekdays"] ?: JsonNull) {
                try {
                    SchoolEventsPayload.decode(body.toString().encodeToByteArray(), 2032).projectedEvents.map { it.classification?.scheduleDay }
                } catch (_: SchoolEventsError) {
                    null
                }
            }
        }
        comparison.finish(minimumCases = 180)
    }

    private fun cases(key: String) = reference.getValue(key).objects()

    private fun previous(step: JsonObject): SchoolEventsSourcePresentation? {
        val differs = when (step.textOrNull("device")) {
            null -> return null
            "difference" -> true
            else -> false
        }
        val link = when (val text = step.text("link")) {
            "unspecified" -> SourceLink.Unspecified
            "ended" -> SourceLink.Ended
            else -> SourceLink.Address(text.removeSurrounding("address(\"", "\")"))
        }
        return SchoolEventsSourcePresentation(
            message = if (differs) "架空の差異" else "架空の結果", warningMessage = "架空の差異".takeIf { differs },
            lastSuccessfulMessage = null, lastSuccessAt = step.instant("deviceAt"), receivedAt = null,
            evidence = if (differs) Evidence.differs else Evidence.unknown, updateWaiting = differs, sourceLink = link,
        )
    }

    private fun json(value: SchoolEventsSourcePresentation) = mapOf(
        "message" to value.message, "warning" to value.warningMessage, "lastMessage" to value.lastSuccessfulMessage,
        "lastAt" to value.lastSuccessAt?.epochSecond, "evidence" to value.evidence.name, "waiting" to value.updateWaiting,
        "official" to value.officialSourceURL, "ended" to value.comparisonEnded,
    )
}
