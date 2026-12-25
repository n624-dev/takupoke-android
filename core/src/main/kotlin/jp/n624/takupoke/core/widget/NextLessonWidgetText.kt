package jp.n624.takupoke.core.widget

import jp.n624.takupoke.core.l10n.tr

/** Text of the Home Screen widgets (#251). */
object NextLessonWidgetText {
    val name: String get() = tr("次の授業")
    val description: String get() = tr("今日の次の授業を表示します。")
    val upcoming: String get() = name
    val inProgress: String get() = tr("授業中")
    val changed: String get() = tr("変更あり")
    val unconfirmedTime: String get() = tr("時刻未確認")
    val finished: String get() = tr("今日の授業は終わりました。")
    val noLessons: String get() = tr("授業はありません。")
    val stale: String get() = tr("アプリを開くと今日の予定を表示します。")
    val later: String get() = tr("このあと")

    val todayName: String get() = tr("今日の予定")
    val todayDescription: String get() = tr("今日の授業を順に表示します。")
    val weekName: String get() = tr("今週の時間割")
    val weekDescription: String get() = tr("月曜から金曜までの時間割を表示します。土曜と日曜は次の週を表示します。")
    val changesName: String get() = tr("時間割変更一覧")
    val changesDescription: String get() = tr("今日以降の時間割変更を表示します。")
    val noChanges: String get() = tr("今日以降の時間割変更はありません。")
    val eventsName: String get() = tr("学校行事")
    val eventsDescription: String get() = tr("これからの学校行事を表示します。")
    val noEvents: String get() = tr("これからの学校行事はありません。")
    val countdownName: String get() = tr("カウントダウン")
    val countdownDescription: String get() = tr("ホームと同じカウントダウンを最大3件表示します。")
    val noCountdowns: String get() = tr("ホームに表示するカウントダウンはありません。")

    /** The countdown phase labels are Home's. */
    fun phase(phase: WidgetSnapshot.CountdownPhase): String = when (phase) {
        is WidgetSnapshot.CountdownPhase.Before -> tr("まで あと%lld日", phase.days)
        WidgetSnapshot.CountdownPhase.Today -> tr("今日")
        WidgetSnapshot.CountdownPhase.FirstDay -> tr("今日から")
        WidgetSnapshot.CountdownPhase.InProgress -> tr("期間中")
        WidgetSnapshot.CountdownPhase.LastDay -> tr("最終日")
    }

    /** The days left as the main text of the countdown; the number is drawn larger. */
    fun daysLeft(count: Int): String = tr("widget.countdown.left %lld", count)

    fun period(start: Int, end: Int): String =
        if (start == end) tr("%lld限", start) else tr("%lld〜%lld限", start, end)

    /** The periods without the English word, where the full text would be cut. The Japanese text is the same. */
    fun periodNumbers(start: Int, end: Int): String =
        if (start == end) tr("widget.period.number %lld", start) else tr("widget.period.numbers %lld %lld", start, end)

    fun moreLessons(count: Int): String = tr("ほか%lld件", count)
}
