package jp.n624.takupoke.core.countdown

import java.time.Instant
import java.time.LocalDate
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.events.CountdownSourceEvidence
import jp.n624.takupoke.core.events.SchoolEventsPayload

/** Everything outside the countdown that an update reads, taken at one moment on the main thread. */
data class CountdownInputs(
    val events: Map<Int, SchoolEventsPayload> = emptyMap(),
    val sourceEvidence: Map<Int, CountdownSourceEvidence> = emptyMap(),
    val announcementCoverage: Map<Int, CountdownAnnouncementCoverage> = emptyMap(),
    /** The half year of the opened school data; null while it is not usable. */
    val loadedPeriod: SchoolDataPeriod? = null,
    val selection: CountdownClassSelection = CountdownClassSelection(emptyList(), false),
    /** Null while the documents are still being opened. */
    val exams: CountdownExamSources? = null,
)

internal class CountdownEvaluated(val cards: CountdownAutomaticCards, val schoolExams: List<CountdownPublicEvent>)

/** Turns the saved settings and the inputs into cards. */
internal class CountdownEvaluation(
    private val inputs: CountdownInputs,
    private val index: CountdownEventCache.Index,
    private val today: LocalDate,
    private val now: Instant,
) {
    private fun evidence(year: Int): CountdownSourceEvidence =
        inputs.sourceEvidence[year] ?: CountdownSourceEvidence(CountdownAvailability.sourcePending, null)

    fun fixed(registration: CountdownRegistration): CountdownCard = when (val target = registration.target) {
        is CountdownRegistration.Target.Personal -> CountdownCard(
            registration.id, target.dates.title, target.dates, registration.preferences, CountdownAvailability.available,
        )
        is CountdownRegistration.Target.School -> {
            val published = index.byReference[target.reference]
            val evidence = when {
                published == null && target.reference.year !in index.completeYears ->
                    CountdownSourceEvidence(CountdownAvailability.missingYear, null)
                published == null -> CountdownSourceEvidence(CountdownAvailability.missingEvent, null)
                published.dates != target.lastSaved -> CountdownSourceEvidence(CountdownAvailability.sourcePending, null)
                else -> evidence(target.reference.year)
            }
            CountdownCard(
                registration.id, target.alias ?: target.lastSaved.title, target.lastSaved, registration.preferences,
                evidence.availability, reference = target.reference, publicSourceFreshUntil = evidence.freshUntil,
            )
        }
    }

    fun automatic(
        automatic: CountdownAutomatic,
        fixedReferences: Set<CountdownEventReference>,
        classProgress: CountdownClassProgress?,
    ): CountdownEvaluated = when {
        !automatic.enabled -> CountdownEvaluated(CountdownAutomaticCards(emptyList()), emptyList())
        automatic.mode == CountdownExamMode.school -> schoolExams(automatic, fixedReferences)
        else -> {
            val cards = selectedClassCards(automatic, inputs.selection, inputs.exams, inputs.loadedPeriod, today, now)
            CountdownEvaluated(CountdownAutomaticCards(cards.map { withClassProgress(it, classProgress) }), emptyList())
        }
    }

    private fun schoolExams(automatic: CountdownAutomatic, fixedReferences: Set<CountdownEventReference>): CountdownEvaluated {
        val candidates = index.events.filter { it.tag == "テスト" && it.dates.end >= today }
            .sortedWith(compareBy<CountdownPublicEvent> { !it.dates.phase(today).active }.then(CountdownPublicEvent.order))
        if (candidates.isEmpty()) {
            val year = SchoolDataPeriod(today).schoolYear
            val availability =
                if (year in index.completeYears) CountdownAvailability.noExam else CountdownAvailability.missingYear
            return CountdownEvaluated(CountdownAutomaticCards(listOf(placeholder(automatic, availability))), emptyList())
        }
        val cards = candidates.map { schoolCard(automatic, it) }
        return CountdownEvaluated(CountdownAutomaticCards(cards, fixedReferences), candidates)
    }

    /** Earlier days belong only to the widget snapshot, never to today's cards or reminders. */
    fun earlierExams(automatic: CountdownAutomatic, first: LocalDate): List<CountdownCard> {
        if (!automatic.enabled || first >= today) return emptyList()
        if (automatic.mode == CountdownExamMode.school) {
            return index.events.filter { it.tag == "テスト" && it.dates.end >= first && it.dates.end < today }
                .map { schoolCard(automatic, it) }
        }
        return selectedClassCards(automatic, inputs.selection, inputs.exams, inputs.loadedPeriod, today, now) {
            it >= first && it < today && SchoolDataPeriod(it) == inputs.loadedPeriod
        }.filter { it.dates != null }
    }

    private fun schoolCard(automatic: CountdownAutomatic, event: CountdownPublicEvent): CountdownCard {
        val evidence = evidence(event.reference.year)
        return CountdownCard(
            automatic.id, event.dates.title, event.dates, automatic.preferences, evidence.availability,
            reference = event.reference,
            examProgress = progress(
                CountdownExamProgressKey.School(event.reference), event.dates.start, event.dates.start,
                automatic.customOrigins.orEmpty(),
            ),
            publicSourceFreshUntil = evidence.freshUntil,
        )
    }

    private fun withClassProgress(card: CountdownCard, classProgress: CountdownClassProgress?): CountdownCard {
        val scope = card.classScope ?: return card
        val goal = card.dates?.start ?: return card
        val (key, start) = CountdownExamProgressKey.forClass(scope, goal, index.events)
        val fallback = CountdownExamProgressKey.ClassDay(scope, goal)
        return card.copy(examProgress = progress(key, start, goal, classProgress?.entries.orEmpty(), fallback))
    }

    private fun progress(
        key: CountdownExamProgressKey,
        examStart: LocalDate,
        goal: LocalDate,
        custom: List<CountdownCustomProgress>,
        fallback: CountdownExamProgressKey? = null,
    ): CountdownExamProgress {
        val saved = custom.firstOrNull { it.key == key } ?: custom.firstOrNull { it.key == fallback }
        val origin = saved?.let { CountdownProgressOrigin.Custom(it.date) }
            ?: CountdownProgressOrigin.announcement(examStart, index.events, index.completeYears) { year ->
                inputs.announcementCoverage[year] ?: CountdownAnnouncementCoverage.missing
            }
        return CountdownExamProgress(key, goal, origin)
    }
}
