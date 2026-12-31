package jp.n624.takupoke.core.countdown

import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import jp.n624.takupoke.core.common.LocalDateSerializer
import jp.n624.takupoke.core.common.schoolYear
import jp.n624.takupoke.core.l10n.tr
import kotlinx.serialization.Required
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class CountdownRegistration(
    @Serializable(with = UuidSerializer::class) val id: UUID,
    val target: Target,
    @Required val preferences: CountdownPreferences = CountdownPreferences(),
) {
    @Serializable
    sealed interface Target {
        @Serializable
        @SerialName("school")
        data class School(
            val reference: CountdownEventReference,
            val lastSaved: CountdownDates,
            val alias: String? = null,
        ) : Target

        @Serializable
        @SerialName("personal")
        data class Personal(val dates: CountdownDates) : Target
    }

    val reference: CountdownEventReference? get() = (target as? Target.School)?.reference

    val valid: Boolean
        get() = preferences.valid && when (target) {
            is Target.Personal -> target.dates.valid && target.dates.ranges.size == 1
            is Target.School -> target.reference.valid && target.lastSaved.valid &&
                target.lastSaved.ranges.all {
                    it.start.schoolYear == target.reference.year && it.end.schoolYear == target.reference.year
                } && target.alias?.let(::validTitle) != false
        }
}

@Suppress("EnumEntryName")
@Serializable
enum class CountdownExamMode {
    school, selectedClass;

    val label: String get() = if (this == school) tr("次の試験期間") else tr("選択クラスの次の試験日")
}

@Serializable
data class CountdownAutomatic(
    @Required val enabled: Boolean = false,
    @Required val mode: CountdownExamMode = CountdownExamMode.school,
    @Required val preferences: CountdownPreferences = CountdownPreferences(lookahead = CountdownLookahead.week),
    val customOrigins: List<CountdownCustomProgress>? = null,
    @Serializable(with = LocalDateSerializer::class) val unlinkedProgressStart: LocalDate? = null,
) {
    val id: UUID get() = identity

    val valid: Boolean
        get() = preferences.valid && unlinkedProgressStart?.isValidCalendarDay != false &&
            CountdownCustomProgress.valid(customOrigins.orEmpty(), isPrivate = false)

    companion object {
        val identity: UUID = UUID.fromString("4a725859-effc-456a-9669-43ee2dbd2bf4")
    }
}

@Serializable
data class CountdownLibrary(
    @Required val version: Int = currentVersion,
    @Required val registrations: List<CountdownRegistration> = emptyList(),
    @Required val automatic: CountdownAutomatic = CountdownAutomatic(),
    @Serializable(with = UuidSerializer::class) val classProgressFile: UUID? = null,
) {
    val valid: Boolean
        get() {
            val references = registrations.mapNotNull { it.reference }
            return (version == 1 || version == currentVersion) && automatic.valid && registrations.all { it.valid } &&
                registrations.none { it.id == automatic.id } &&
                registrations.map { it.id }.toSet().size == registrations.size &&
                references.toSet().size == references.size
        }

    fun canMigrateProgress(availability: CountdownAvailability?): Boolean =
        version == 1 && availability != CountdownAvailability.loading

    /** The migrated library, and the entry for the private class progress when the target is private. */
    fun migrateProgress(to: CountdownExamProgressKey?): Pair<CountdownLibrary, CountdownCustomProgress?> {
        if (version != 1) return this to null
        val previous = automatic.preferences.progressStart
        val preferences = automatic.preferences.copy(progressEnabled = previous != null, progressStart = null)
        val migrated = copy(version = currentVersion, automatic = automatic.copy(preferences = preferences))
        if (previous == null || to == null) {
            return migrated.copy(automatic = migrated.automatic.copy(unlinkedProgressStart = previous)) to null
        }
        val item = CountdownCustomProgress(to, previous)
        if (to.isPrivate) return migrated to item
        return migrated.copy(automatic = migrated.automatic.copy(customOrigins = listOf(item))) to null
    }

    companion object {
        const val currentVersion = 2
    }
}

@Suppress("EnumEntryName")
enum class CountdownAvailability {
    available, loading, missingYear, missingEvent, sourcePending, sourceChecking, sourceCheckFailed, sourceDifference,
    noClass, noExam, noDocument, notAnalysed, analysisFailed, expired, previousResult,
    changesUnavailable, changesUnconfirmed;

    val label: String?
        get() = when (this) {
            available -> null
            loading -> tr("資料を確認中")
            missingYear -> tr("行事ID付きの学校行事を取得してください。")
            missingEvent -> tr("元の行事を確認できません。対象を選び直してください。")
            sourcePending -> tr("保存済みの版は元PDFとの一致が未確認です。保存済みの日程を使っています。")
            sourceChecking -> tr("元PDFとの一致を確認中です。保存済みの日程を使っています。")
            sourceCheckFailed -> tr("元PDFとの一致を確認できませんでした。保存済みの日程を使っています。")
            sourceDifference -> tr("保存済みの版と元PDFに差異があります。日程が変わった可能性があります。")
            noClass -> tr("時間割でクラスを選択してください。")
            noExam -> tr("保存済みの資料に該当する試験がありません。")
            noDocument -> tr("試験時間割は未取得です。")
            notAnalysed -> tr("試験時間割は未解析です。")
            analysisFailed -> tr("試験時間割を解析できませんでした。")
            expired -> tr("試験時間割の保存期間が終了しました。")
            previousResult -> tr("試験時間割は前回の正常な解析結果です。")
            changesUnavailable -> tr("時間割変更を読み込めません。試験時間割の日程を使っています。")
            changesUnconfirmed -> tr("時間割変更の最新の内容は未確認です。保存済みの日程を使っています。")
        }

    /** Saved dates stay in use while they cannot be confirmed. Only a target that is known to be gone has none. */
    val usesSavedDates: Boolean
        get() = when (this) {
            available, previousResult, missingYear, sourcePending, sourceChecking, sourceCheckFailed, sourceDifference,
            changesUnavailable, changesUnconfirmed -> true
            loading, missingEvent, noClass, noExam, noDocument, notAnalysed, analysisFailed, expired -> false
        }

    /** The dates cannot be read now, which does not mean that the exams are gone. Reservations made before stay. */
    val keepsReservations: Boolean
        get() = when (this) {
            loading, missingYear, notAnalysed, analysisFailed, changesUnavailable, changesUnconfirmed -> true
            else -> false
        }

    companion object
}

/** What a notification says when its date is known not to be certain. */
@Suppress("EnumEntryName")
enum class CountdownCaveat {
    dateMayHaveChanged, changesUnconfirmed;

    val notificationText: String
        get() = when (this) {
            dateMayHaveChanged -> tr("日程が変わった可能性があります。アプリで確認してください。")
            changesUnconfirmed -> tr("時間割変更は未確認です。アプリで確認してください。")
        }
}

data class CountdownCard(
    val id: UUID,
    val title: String,
    val dates: CountdownDates?,
    val preferences: CountdownPreferences,
    val availability: CountdownAvailability,
    val reference: CountdownEventReference? = null,
    val expiry: Instant? = null,
    val classSubjects: List<String> = emptyList(),
    val evidence: String = "",
    val classScope: String? = null,
    val examProgress: CountdownExamProgress? = null,
    /** The exam timetable was replaced by a file whose dates are not known yet. */
    val sourceReplaced: Boolean = false,
) {
    val caveat: CountdownCaveat?
        get() = when {
            sourceReplaced || availability == CountdownAvailability.sourceDifference -> CountdownCaveat.dateMayHaveChanged
            availability == CountdownAvailability.changesUnavailable ||
                availability == CountdownAvailability.changesUnconfirmed -> CountdownCaveat.changesUnconfirmed
            else -> null
        }
    val targetKey: String get() = reference?.key ?: if (expiry == null) id.toString() else evidence
    val noticeTarget: CountdownNoticeTarget get() = CountdownNoticeTarget(id, targetKey)
    val isPrivate: Boolean get() = expiry != null

    fun progress(on: LocalDate): CountdownProgress {
        if (!preferences.showsProgress || dates == null) return CountdownProgress.Hidden
        val origin = if (id == CountdownAutomatic.identity) examProgress?.origin?.date else preferences.progressStart
        return dates.progress(from = origin, on = on)
    }

    fun isFinished(on: LocalDate): Boolean = availability.usesSavedDates && dates?.phase(on) == CountdownPhase.Finished

    companion object {
        /** Cards with dates first: the running ones, then by start and end. */
        fun sorted(cards: List<CountdownCard>, today: LocalDate): List<CountdownCard> {
            val (dated, undated) = cards.partition { it.dates != null }
            val order = compareBy<CountdownCard> { it.dates?.phase(today)?.active != true }
                .thenBy { it.dates?.start }.thenBy { it.dates?.end }.thenBy { it.targetKey }.thenBy { it.id.toString() }
            return dated.sortedWith(order) + undated.sortedBy { it.id.toString() }
        }

        fun home(cards: List<CountdownCard>, today: LocalDate): List<CountdownCard> = sorted(
            cards.filter { card ->
                card.preferences.showsOnHome && card.availability.usesSavedDates && card.dates != null &&
                    card.preferences.lookahead.includes(card.dates.phase(today))
            },
            today,
        ).take(3)
    }
}

/** The automatic exam to show, and every exam that gets reminders. A fixed registration of the same event wins. */
class CountdownAutomaticCards(val ordered: List<CountdownCard>, fixedReferences: Set<CountdownEventReference> = emptySet()) {
    val notificationTargets: List<CountdownCard> = ordered.filter { it.reference == null || it.reference !in fixedReferences }
    val displayed: CountdownCard? = ordered.firstOrNull()?.takeIf { it.reference == null || it.reference !in fixedReferences }
}
