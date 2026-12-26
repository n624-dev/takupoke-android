package jp.n624.takupoke.core.home

import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.mapping.DistributedDataState
import jp.n624.takupoke.core.status.StatusPresentation

/** Names saved data with a newer version, or returns null if there is none. */
fun homeUpdateNotice(
    links: DistributedDataState<*>,
    mappings: DistributedDataState<*>,
    times: DistributedDataState<*>,
    syllabus: DistributedDataState<*>,
): String? = StatusPresentation.updateNotice(
    buildList {
        if (links.current != null && links.updateAvailable) add(tr("一覧"))
        if (mappings.current != null && mappings.updateAvailable) add(tr("名称データ"))
        if (times.current != null && times.updateAvailable) add(tr("授業時刻"))
        if (syllabus.current != null && syllabus.updateAvailable) add(tr("シラバス"))
    },
)
