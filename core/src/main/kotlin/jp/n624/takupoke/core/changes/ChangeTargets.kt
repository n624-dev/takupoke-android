package jp.n624.takupoke.core.changes

import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.l10n.tr
import kotlinx.serialization.Serializable

/** The part of one source row's 「全」 that has no class definition. */
@Serializable
data class ChangeUnresolvedTargets(
    val sourceRow: Int,
    val date: String,
    val period: String,
    val scope: Scope,
    val confirmed: List<String>,
    val catalogVersion: Int? = null,
    val original: String,
    val readableOriginal: String,
    val originalRowFingerprint: String? = null,
) {
    @Serializable
    data class Scope(val schoolYear: Int, val grades: List<String>, val reason: Reason) {
        enum class Reason { undefinedSchoolYear, undefinedGrade }

        val label: String
            get() {
                val gradeList = grades.joinToString(if (JapaneseDateDisplay.isEnglish(JapaneseDateDisplay.locale)) ", " else "、")
                return when (reason) {
                    Reason.undefinedSchoolYear -> tr("%@年度の対象定義なし（学 年 %@）", schoolYear.toString(), gradeList)
                    Reason.undefinedGrade -> tr("%@年度の学 年 %@ の対象定義なし", schoolYear.toString(), gradeList)
                }
            }

        fun includes(className: String): Boolean = className.substringBefore('_') in grades
    }

    val id: Int get() = sourceRow
    val summary: String get() = tr("%lld行目の「全」・%@", sourceRow, scope.label)

    companion object {
        fun selectableClasses(pending: List<ChangeUnresolvedTargets>): List<String> =
            SchoolClassCatalog.selectable.filter { name -> pending.any { it.scope.includes(name) } }
    }
}

data class ChangeResolution(
    val records: List<ScheduleChange> = emptyList(),
    val unresolved: List<ChangeUnresolvedTargets> = emptyList(),
) {
    val isEmpty: Boolean get() = records.isEmpty() && unresolved.isEmpty()
}

/** Which day, grade and period still wait for a class definition. */
class PendingChangeCoverage(targets: List<ChangeUnresolvedTargets>) {
    private data class DayGrade(val date: String, val grade: String)
    private class Periods {
        var hasUnknown = false
        val confirmed = mutableSetOf<Int>()
    }

    private val periods = mutableMapOf<DayGrade, Periods>()

    init {
        for (target in targets) {
            val affected = ScheduleChange.periods(target.period)
            for (grade in target.scope.grades) {
                val entry = periods.getOrPut(DayGrade(target.date, grade), ::Periods)
                if (affected != null) entry.confirmed += affected else entry.hasUnknown = true
            }
        }
    }

    fun includes(date: String, className: String, period: String): Boolean {
        val affected = periodsFor(date, className) ?: return false
        val slots = ScheduleChange.periods(period)
        return affected.hasUnknown || slots == null || slots.any { it in affected.confirmed }
    }

    fun includes(row: ScheduleChange): Boolean = includes(row.changeDate, row.displayClassName, row.period)

    fun affectedTimetablePeriods(row: ScheduleChange): List<Int>? {
        val slots = row.detailPeriods ?: return null
        val affected = periodsFor(row.changeDate, row.displayClassName) ?: return emptyList()
        return if (affected.hasUnknown) slots else slots.filter { it in affected.confirmed }
    }

    data class Partition(val pending: String, val confirmed: String)

    fun partition(date: String, className: String, period: String): Partition? {
        val affected = periodsFor(date, className)?.takeUnless { it.hasUnknown } ?: return null
        val (pending, confirmed) = (ScheduleChange.periods(period) ?: return null).partition { it in affected.confirmed }
        if (pending.isEmpty() || confirmed.isEmpty()) return null
        return Partition(pending.joinToString(","), confirmed.joinToString(","))
    }

    private fun periodsFor(date: String, className: String): Periods? =
        periods[DayGrade(date, className.substringBefore('_'))]
}
