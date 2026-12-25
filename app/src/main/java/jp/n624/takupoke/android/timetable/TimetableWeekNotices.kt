package jp.n624.takupoke.android.timetable

import java.time.LocalDate
import jp.n624.takupoke.android.changes.changePendingMessage
import jp.n624.takupoke.android.timetable.TimetableWeekNotice.Action
import jp.n624.takupoke.core.changes.ChangeNormalizer
import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.common.schoolYear
import jp.n624.takupoke.core.events.SchoolEventsCoverage
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.special.TimetableDisplayText
import jp.n624.takupoke.core.status.ReferenceTimetableNotice
import jp.n624.takupoke.core.timetable.TimetableDaySchedule.DayIssue
import jp.n624.takupoke.core.timetable.TimetableDaySchedule.DocumentNotice
import jp.n624.takupoke.core.timetable.TimetableDaySchedule.RequiredDocument
import jp.n624.takupoke.core.timetable.TimetableDaySchedule.WeekIssue

/** One fact about the shown week that needs attention. A notice without [summary] is not counted as a warning. */
data class TimetableWeekNotice(
    val id: String,
    val summary: String?,
    val message: String,
    val scope: String? = null,
    val warning: Boolean = true,
    val loading: String? = null,
    val action: Action? = null,
) {
    /** Where the user can check or repair it. */
    sealed interface Action {
        val title: String

        data object Timetable : Action {
            override val title get() = tr("通常時間割の資料を確認")
        }

        data object Changes : Action {
            override val title get() = tr("時間割変更の資料を確認")
        }

        data object WeekdayOverride : Action {
            override val title get() = tr("曜日振替の学校行事を確認")
        }

        data class Special(val kind: SpecialScheduleKind) : Action {
            override val title get() = tr("%@の資料を確認", kind.title)
        }

        data object Events : Action {
            override val title get() = tr("学校行事を確認")
        }

        data object ReloadEvents : Action {
            override val title get() = tr("学校行事を再読み込み")
        }

        data object ReloadSpecials : Action {
            override val title get() = tr("試験・返却資料を再読み込み")
        }
    }
}

private typealias Notice = TimetableWeekNotice

internal fun weekNotices(
    sources: TimetableSources,
    content: TimetableContent,
    week: LocalDate,
    configuredSchoolYear: String,
): List<TimetableWeekNotice> {
    val days = (0L..6L).map(week::plusDays)
    val issues = content.schedule.weekIssues(days, content.classes)
    val year = ChangeNormalizer.effectiveSchoolYear(configuredSchoolYear, content.today)
    return buildList {
        addAll(timetableNotices(sources, issues.filter { it.issue.document == RequiredDocument.Timetable }, year))
        if (content.includesChanges) addAll(changeNotices(sources, content, days, year))
        issues.firstOrNull { it.issue == DayIssue.WeekdayOverride }?.let { issue ->
            add(
                Notice(
                    "timetable-warning-weekday", tr("曜日振替は未反映"), tr("曜日振替を確定できません。曜日振替を反映していません。"),
                    scope = issue.scopeLabel, action = Action.WeekdayOverride,
                ),
            )
        }
        addAll(specialNotices(sources, issues))
        addAll(eventNotices(sources.events, days))
    }
}

private fun timetableNotices(sources: TimetableSources, issues: List<WeekIssue>, year: Int?): List<Notice> = buildList {
    val notice = DocumentNotice.material(sources.materials, MaterialKind.timetable, year)
    if (notice != null && (issues.isNotEmpty() || notice.cause != DocumentNotice.Cause.unselected)) {
        add(
            Notice(
                "timetable-warning-timetable",
                summary = notice.weekSummary(MaterialKind.timetable.title, sources.materialsLoad.busy),
                message = notice.message(MaterialKind.timetable.title),
                scope = issues.firstOrNull { it.issue == DayIssue.TimetableMissing }?.scopeLabel,
                warning = notice.showsWarning,
                action = Action.Timetable,
            ),
        )
    }
    for (issue in issues) {
        if (issue.issue == DayIssue.TimetableMissing && notice != null) continue
        val (name, summary) = when (issue.issue) {
            DayIssue.TermUnknown -> "termUnknown" to tr("通常時間割の学期は未確認")
            DayIssue.OutsideTerm -> "outsideTerm" to tr("通常時間割の対象外の日があります")
            DayIssue.ClassMissing -> "classMissing" to tr("選択したクラスの通常時間割がありません")
            else -> "timetableMissing" to tr("通常時間割は未反映")
        }
        add(Notice("timetable-warning-timetable-$name", summary, issue.issue.message, issue.scopeLabel, action = Action.Timetable))
    }
}

private fun changeNotices(sources: TimetableSources, content: TimetableContent, days: List<LocalDate>, year: Int?): List<Notice> = buildList {
    val notice = DocumentNotice.material(sources.materials, MaterialKind.changes, year)
    val index = content.schedule.sourceIndex
    val pending = days.map { it to index.pendingChanges(it, content.classes) }.filter { it.second.isNotEmpty() }
    if (notice != null) {
        val coveredByPending = notice.cause == DocumentNotice.Cause.previous && notice.previousTargetsUnknown && pending.isNotEmpty()
        add(
            Notice(
                "timetable-warning-changes",
                summary = if (coveredByPending) null else notice.weekSummary(MaterialKind.changes.title, sources.materialsLoad.busy),
                message = notice.message(MaterialKind.changes.title),
                warning = notice.showsWarning,
                action = Action.Changes,
            ),
        )
    }
    if (pending.isNotEmpty()) {
        val scope = pending.joinToString(if (JapaneseDateDisplay.isEnglish(JapaneseDateDisplay.locale)) ", " else "、") { (day, targets) ->
            val classes = content.classes.filter { name -> targets.any { it.scope.includes(name) } }
            tr("%@（%@）", JapaneseDateDisplay.monthDay(day), TimetableDisplayText.classNames(classes))
        }
        add(
            Notice(
                "week-change-pending-targets", tr("時間割変更の対象は確認待ち"), changePendingMessage(pending.flatMap { it.second }),
                scope, action = Action.Changes,
            ),
        )
    }
}

private fun specialNotices(sources: TimetableSources, issues: List<WeekIssue>): List<Notice> = buildList {
    val specials = sources.specials
    val source = ReferenceTimetableNotice.Source.specialSchedules
    if (!specials.ready) {
        add(
            if (specials.loadFailed) {
                Notice(
                    "timetable-warning-special-load", tr("試験・返却資料を読み込めません"),
                    ReferenceTimetableNotice.unavailable(source), action = Action.ReloadSpecials,
                )
            } else {
                Notice(
                    "timetable-special-loading", null, ReferenceTimetableNotice.checking(source),
                    warning = false, loading = tr("試験・返却資料を読み込み中⋯"),
                )
            },
        )
    }
    for (kind in SpecialScheduleKind.entries) {
        val issue = issues.firstOrNull { it.issue == DayIssue.Special(kind) }
        val notice = DocumentNotice.special(specials, kind)
        if (issue == null && (notice == null || notice.cause == DocumentNotice.Cause.unselected)) continue
        val needsScope = notice?.hasPrevious == true && issue != null
        val message = listOfNotNull(
            notice?.message(kind.title),
            issue?.issue?.message.takeIf { notice == null || needsScope },
        ).joinToString(" ")
        val summary = when {
            !specials.ready -> null
            notice != null -> notice.weekSummary(kind.title, specials.busy, hasUncoveredScope = needsScope)
            else -> tr("%@は未反映", kind.title)
        }
        add(
            Notice(
                "timetable-warning-${kind.name}", summary, message, issue?.scopeLabel,
                warning = notice?.showsWarning ?: (specials.ready || specials.loadFailed),
                action = Action.Special(kind),
            ),
        )
    }
}

private fun eventNotices(events: EventsSource, days: List<LocalDate>): List<Notice> {
    val source = ReferenceTimetableNotice.Source.schoolEvents
    if (!events.load.ready) {
        val failed = events.load.failed && !events.load.busy
        return listOf(
            if (failed) {
                Notice(
                    "timetable-warning-events-load", tr("学校行事を読み込めません"),
                    ReferenceTimetableNotice.unavailable(source), action = Action.ReloadEvents,
                )
            } else {
                Notice(
                    "timetable-events-loading", null, ReferenceTimetableNotice.checking(source),
                    warning = false, loading = tr("学校行事を読み込み中⋯"),
                )
            },
        )
    }
    val coverage = SchoolEventsCoverage(events.savedYears)
    val missing = days.filterNot { coverage.contains(it) }
    val (unreadable, uncached) = missing.partition { it.schoolYear in events.failedCacheYears }
    val (checking, unacquired) = uncached.partition { it.schoolYear in events.checkingYears }
    return buildList {
        if (unacquired.isNotEmpty()) {
            add(
                Notice(
                    "timetable-warning-events-coverage", tr("学校行事は未取得"), tr("学校行事は未取得です。"),
                    JapaneseDateDisplay.dateList(unacquired), warning = false, action = Action.Events,
                ),
            )
        }
        if (checking.isNotEmpty()) {
            add(
                Notice(
                    "timetable-events-checking", null, tr("学校行事を確認中"),
                    JapaneseDateDisplay.dateList(checking), warning = false, action = Action.Events,
                ),
            )
        }
        events.cacheWarning?.let { warning ->
            val scope = if (unreadable.isEmpty()) null else JapaneseDateDisplay.dateList(unreadable)
            add(Notice("timetable-warning-events-cache", tr("保存済みの学校行事を読み込めません"), warning, scope, action = Action.Events))
        }
        // One notice for the years that wait for the publisher and one for the unconfirmed ones.
        for (matching in events.sourceWarnings.groupBy { it.updateWaiting }.values) {
            val years = matching.map { it.year }.toSet()
            val scope = days.filter { it.schoolYear in years }
            add(
                Notice(
                    "timetable-warning-events-${matching.first().year}",
                    if (matching.first().updateWaiting) tr("学校行事は配信元の更新待ち") else tr("学校行事の更新は未確認"),
                    matching.joinToString("\n") { tr("%@年度：%@", it.year.toString(), it.message) },
                    if (scope.isEmpty()) null else JapaneseDateDisplay.dateList(scope),
                    action = Action.Events,
                ),
            )
        }
    }
}
