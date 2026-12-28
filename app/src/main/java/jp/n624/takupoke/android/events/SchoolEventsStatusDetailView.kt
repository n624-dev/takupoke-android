package jp.n624.takupoke.android.events

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.Instant
import jp.n624.takupoke.android.shell.FormScreen
import jp.n624.takupoke.android.shell.LabeledContent
import jp.n624.takupoke.android.shell.LocalNavigator
import jp.n624.takupoke.android.shell.NavigationRow
import jp.n624.takupoke.android.shell.Section
import jp.n624.takupoke.android.status.StatusRow
import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.events.SchoolEventsModel
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.status.StatusPresentation

/**
 * The School Events row of the status screen: dates, the source PDF comparison, the publisher review
 * and the saved version, with the reason for the current state. The states come from the status screen.
 */
@Composable
fun SchoolEventsStatusDetailView(
    events: SchoolEventsModel,
    year: Int?,
    eventsStatus: StatusPresentation,
    eventsReview: StatusPresentation,
    eventsLastReviewedAt: Instant?,
    eventsRevision: StatusPresentation,
) {
    val state by events.state.collectAsStateWithLifecycle()
    val navigator = LocalNavigator.current
    val saved = year?.let { state.saved[it] }
    val source = year?.let { sourcePresentation(events, it) }
    FormScreen(tr("学校行事の確認状況")) {
        Section {
            StatusRow(
                tr("学校行事"), eventsStatus, Modifier.testTag("status-events-detail"),
                subtitle = year?.let(JapaneseDateDisplay::schoolYear),
            )
            if (source != null && (source.updateWaiting || source.comparisonEnded)) SchoolEventsSourceLink(source)
        }
        if (saved != null && (saved.lastEventsCheckedAt != null || saved.fetchedAt != null)) {
            Section(tr("日時")) {
                saved.lastEventsCheckedAt?.let { LabeledContent(tr("行事データの更新確認"), JapaneseDateDisplay.dateTime(it)) }
                saved.fetchedAt?.let { LabeledContent(tr("行事データの最終更新"), JapaneseDateDisplay.dateTime(it)) }
            }
        }
        Section(tr("照合結果")) {
            if (source != null) {
                // While waiting, the message is already in the status row above.
                LabeledContent(tr("元PDFの確認"), if (source.updateWaiting) tr("更新待ち") else source.message)
                val previous = source.lastSuccessfulMessage
                val date = source.lastSuccessAt
                if (previous != null && date != null) {
                    LabeledContent(tr("最終成功の結果"), previous)
                    LabeledContent(tr("元資料の最終確認"), JapaneseDateDisplay.dateTime(date))
                }
            }
            StatusRow(
                tr("行事の内容レビュー"), eventsReview, Modifier.testTag("status-events-review"),
                date = eventsLastReviewedAt, dateLabel = tr("最終レビュー"),
            )
            StatusRow(tr("端末に保存した行事"), eventsRevision, Modifier.testTag("status-events-revision"))
        }
        Section {
            NavigationRow(tr("学校行事を開く")) { navigator.push("events") { SchoolEventsSettingsView(events) } }
        }
    }
}
