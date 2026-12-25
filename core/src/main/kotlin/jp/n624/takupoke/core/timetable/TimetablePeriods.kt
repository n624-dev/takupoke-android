package jp.n624.takupoke.core.timetable

import jp.n624.takupoke.core.l10n.tr

/** The timetable shows at least 8 periods and grows when the shown data has later ones (#259). */
object TimetablePeriods {
    const val minimum = 8

    /** Guards against abnormal input only. A later period is reported as unreadable, not dropped silently. */
    const val limit = 12
    val all: IntRange = 1..limit

    /** The periods to show for these last periods, from 1 to at least the 8th. */
    fun shown(lastPeriods: Iterable<Int>): IntRange =
        1..minOf(limit, maxOf(minimum, lastPeriods.maxOrNull() ?: minimum))
}

/** [rawValue] is the stored setting; [title] is the displayed text. */
enum class ChangeRange(val rawValue: String) {
    today("今日以降"),
    week("この週"),
    all("全件");

    val title: String get() = tr(rawValue)

    companion object {
        fun fromRawValue(value: String?): ChangeRange? = entries.firstOrNull { it.rawValue == value }
    }
}
