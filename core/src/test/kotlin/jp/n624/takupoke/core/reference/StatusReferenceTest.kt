package jp.n624.takupoke.core.reference

import java.time.Instant
import java.util.Locale
import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.events.SchoolEventsSourcePresentation
import jp.n624.takupoke.core.events.SchoolEventsSourcePresentation.Evidence
import jp.n624.takupoke.core.mapping.DistributedRevisionConfirmation
import jp.n624.takupoke.core.mapping.DistributedRevisionConfirmation.Installation
import jp.n624.takupoke.core.mapping.MappingRevisionResult
import jp.n624.takupoke.core.status.DataStatusItem
import jp.n624.takupoke.core.status.DataUpdateState
import jp.n624.takupoke.core.status.NetworkPathState
import jp.n624.takupoke.core.status.ServiceStatusSnapshot
import jp.n624.takupoke.core.status.StatusPresentation
import kotlin.test.Test
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** The wording and colors of every state that the status screens can show. */
class StatusReferenceTest {
    private val reference = Reference.load("status").jsonObject

    @Test
    fun dataStatesMatchIos() {
        val comparison = Comparison("status data")
        val names = listOf("架空データA", "架空データB", "架空データC")
        for (case in cases("summaries")) comparison.case(case.texts("states").joinToString(), case.getValue("summary")) {
            json(StatusPresentation.dataSummary(names.zip(case.texts("states")) { name, state -> DataStatusItem(name, DataUpdateState.valueOf(state)) }))
        }
        for (case in cases("downloads")) {
            val id = listOf("acquired", "available", "failed", "busy").filter(case::flag).joinToString("+") + " " + case.text("confirmation")
            comparison.case(id, JsonObject(case.filterKeys { it == "state" || it == "status" })) { download(case) }
        }
        comparison.finish(minimumCases = 256)
    }

    @Test
    fun schoolEventStatesMatchIos() {
        val comparison = Comparison("status events")
        for (case in cases("events")) {
            val flags = case.int("flags")
            val extra = case.int("extra")
            val evidence = case.text("evidence").lowercase()
            comparison.case("flags $flags $evidence $extra", case.getValue("status")) {
                val source = SchoolEventsSourcePresentation(
                    message = "架空の確認結果", warningMessage = "架空の警告".takeIf { extra and 1 != 0 }, lastSuccessfulMessage = null,
                    lastSuccessAt = null, receivedAt = null, evidence = Evidence.valueOf(evidence), updateWaiting = extra and 2 != 0,
                )
                json(
                    StatusPresentation.schoolEvents(
                        ready = flags and 1 == 0, failed = flags and 2 != 0, checking = flags and 4 != 0,
                        cacheFailed = flags and 8 != 0, acquired = flags and 16 != 0,
                        source = source.takeUnless { extra == 0 && evidence == "unknown" },
                    ),
                )
            }
        }
        comparison.finish(minimumCases = 512)
    }

    @Test
    fun serviceStatesMatchIos() {
        val comparison = Comparison("status services")
        for (case in cases("monitors")) comparison.case(case.text("state"), JsonObject(case - "state")) {
            val state = ServiceStatusSnapshot.State.entries.first { it.rawValue == case.text("state") }
            mapOf("current" to json(state.presentation), "history" to json(ServiceStatusSnapshot.historyPresentation(state)))
        }
        for (case in cases("texts")) comparison.case(case.text("text"), case.getValue("shown")) {
            ServiceStatusSnapshot.incidentText(case.text("text"))
        }
        for (case in cases("durations")) comparison.case("${case.number("seconds")} s", case.getValue("shown")) {
            JapaneseDateDisplay.duration(case.number("seconds"), locale = Locale.JAPAN)
        }
        for (case in cases("network")) comparison.case(case.text("path"), case.getValue("status")) {
            json(StatusPresentation.network(NetworkPathState.entries.firstOrNull { it.name.equals(case.text("path"), ignoreCase = true) }))
        }
        comparison.finish(minimumCases = 35)
    }

    private fun cases(key: String) = reference.getValue(key).objects()

    private fun json(value: StatusPresentation) = mapOf(
        "title" to value.title, "tone" to value.tone.name, "detail" to value.detail, "state" to value.updateState?.name,
    )

    private fun download(case: JsonObject): Any {
        val at = Instant.ofEpochSecond(1_964_000_000)
        val installed = Installation("A".repeat(43), at)
        val confirmation = when (val name = case.text("confirmation")) {
            "none" -> null
            "unchanged" -> DistributedRevisionConfirmation.checked(installed, MappingRevisionResult.Unchanged, at)
            "adopted" -> DistributedRevisionConfirmation.adopted(installed, at)
            "failed" -> DistributedRevisionConfirmation.failed(installed, null, at)
            else -> error("Unknown confirmation $name")
        }
        val acquired = case.flag("acquired")
        val available = case.flag("available")
        val failed = case.flag("failed")
        val busy = case.flag("busy")
        return mapOf(
            "state" to DataUpdateState.distributed(acquired, available, failed, busy, confirmation).name,
            "status" to json(StatusPresentation.downloaded(acquired, available, failed, busy, confirmation)),
        )
    }
}
