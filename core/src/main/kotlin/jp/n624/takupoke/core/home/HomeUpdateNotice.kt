package jp.n624.takupoke.core.home

import jp.n624.takupoke.core.l10n.tr
import jp.n624.takupoke.core.mapping.DistributedDataState

fun homeUpdateNotice(times: DistributedDataState<*>): String? =
    if (times.current != null && times.updateAvailable) tr("授業時刻に更新があります") else null
