package jp.n624.takupoke.android.materials

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import jp.n624.takupoke.android.shell.ButtonRow
import jp.n624.takupoke.android.shell.InlineWarning
import jp.n624.takupoke.android.shell.LabeledContent
import jp.n624.takupoke.android.shell.ListRow
import jp.n624.takupoke.android.shell.LocalApplicationData
import jp.n624.takupoke.android.status.StatusLabel
import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.materials.AcquisitionAttempt
import jp.n624.takupoke.core.materials.FileCheckRun
import jp.n624.takupoke.core.materials.FileMonitorProblems
import jp.n624.takupoke.core.materials.FilePipeline
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Source
import jp.n624.takupoke.core.materials.MaterialsModel
import jp.n624.takupoke.core.materials.SpecialSchedulesModel
import jp.n624.takupoke.core.status.StatusPresentation

/** Progress while the run is going, then its result with the time it finished. */
@Composable
fun FileCheckRunView(run: FileCheckRun) {
    if (run.isFinished) {
        val message = run.resultMessage ?: return
        ListRow(Modifier.testTag("file-check-result").semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
            StatusLabel(StatusPresentation(message, run.resultTone))
            run.finishedAt?.let { Caption(tr("%@に完了", JapaneseDateDisplay.dateTime(it))) }
        }
    } else {
        ListRow(Modifier.testTag("file-check-progress").semantics(mergeDescendants = true) {}) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                Text(run.progressTitle, style = MaterialTheme.typography.bodyMedium)
            }
            run.progressDetail?.let { Caption(it) }
        }
    }
}

@Composable
internal fun Caption(text: String, modifier: Modifier = Modifier) =
    Text(text, modifier, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)

/** One file's own check button with the check's progress or result. */
@Composable
fun SingleFileCheckSection(source: Source, disabled: Boolean, beforeCheck: () -> Boolean = { true }) {
    val center = LocalApplicationData.current.fileCheckCenter
    val state by center.state.collectAsState()
    val run = state.singleFiles[source]
    ButtonRow(
        tr("このファイルの更新を確認"),
        Modifier.testTag("file-check-single"),
        enabled = !disabled && run?.isFinished != false,
    ) { if (beforeCheck()) center.check(source) }
    if (run != null) FileCheckRunView(run)
}

/**
 * 「直近の確認」: when the latest check of this file ran and how it ended, by any route. 「最終確認成功」 stays the
 * date of the last successful check.
 */
@Composable
fun LatestFileAttemptRow(source: Source, saved: AcquisitionAttempt? = null) {
    val observation by LocalApplicationData.current.files.pipeline.observations.collectAsState()
    LatestFileAttemptRow(observation.providerAttempts[source], saved)
}

@Composable
internal fun LatestFileAttemptRow(status: FilePipeline.Status?, saved: AcquisitionAttempt?) {
    val finished = status?.takeIf { it.attemptedAcquisition || it.acquiredThisAttempt }?.finishedAt
    val (date, result) = when {
        status != null && finished != null -> finished to latestAttemptResult(status)
        saved != null -> saved.date to when {
            saved.wasCancelled -> tr("中止しました")
            saved.failure == null -> tr("確認しました")
            else -> tr("失敗しました")
        }
        else -> return
    }
    LabeledContent(tr("直近の確認"), tr("%@・%@", JapaneseDateDisplay.dateTime(date), result))
}

private fun latestAttemptResult(status: FilePipeline.Status): String = when (FileCheckRun.outcome(status)) {
    FileCheckRun.Outcome.Unchanged -> tr("変更なし")
    FileCheckRun.Outcome.Reanalyzed -> tr("解析結果を更新しました")
    FileCheckRun.Outcome.Updated -> tr("更新しました")
    FileCheckRun.Outcome.Failed -> tr("失敗しました")
    FileCheckRun.Outcome.TimedOut -> tr("更新確認が期限切れになりました")
    FileCheckRun.Outcome.Cancelled -> tr("中止しました")
    FileCheckRun.Outcome.Replaced -> tr("選び直しました")
    FileCheckRun.Outcome.Pending, FileCheckRun.Outcome.WaitingForPrevious, is FileCheckRun.Outcome.Running -> tr("確認中")
}

/** Files whose change monitoring could not start, although automatic checks are on. */
@Composable
fun rememberFailedFileMonitors(materials: MaterialsModel?, specials: SpecialSchedulesModel?): List<Source> {
    val regular = materials?.fileMonitor?.registrations?.collectAsState()?.value.orEmpty()
    val special = specials?.fileMonitor?.registrations?.collectAsState()?.value.orEmpty()
    return FileMonitorProblems.failed(regular + special)
}

@Composable
fun FileMonitorWarning(sources: List<Source>) {
    if (sources.isEmpty()) return
    val names = sources.joinToString(tr("、")) { it.title }
    ListRow(Modifier.testTag("file-monitor-failed")) {
        InlineWarning(tr("%@の変更を自動で確認できません。「このファイルの更新を確認」で確認してください。", names))
    }
}
