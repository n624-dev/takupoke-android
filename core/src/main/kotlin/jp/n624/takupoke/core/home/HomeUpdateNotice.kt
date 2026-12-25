package jp.n624.takupoke.core.home

import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.mapping.DistributedDataState
import jp.n624.takupoke.core.status.StatusPresentation

/** Names the distributed data with a newer version; null without any. Lesson times also ask for their first download. */
fun homeUpdateNotice(
    links: DistributedDataState<*>,
    mappings: DistributedDataState<*>,
    times: DistributedDataState<*>,
    syllabus: DistributedDataState<*>,
): String? = StatusPresentation.updateNotice(
    buildList {
        if (links.current != null && links.updateAvailable) add(tr("一覧"))
        if (mappings.current != null && mappings.updateAvailable) add(tr("名称データ"))
        if (times.updateAvailable) add(tr("授業時刻"))
        if (syllabus.current != null && syllabus.updateAvailable) add(tr("シラバス"))
    },
)
