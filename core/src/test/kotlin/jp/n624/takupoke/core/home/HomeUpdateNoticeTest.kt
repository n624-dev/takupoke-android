package jp.n624.takupoke.core.home

import jp.n624.takupoke.core.mapping.DistributedDataState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class HomeUpdateNoticeTest {
    private val same = DistributedDataState(current = "架空")
    private val newer = same.copy(updateAvailable = true)
    private val notDownloaded = DistributedDataState<String>(updateAvailable = true)

    @Test
    fun `only lesson times require a manual update`() {
        assertNull(homeUpdateNotice(same))
        assertNull(homeUpdateNotice(same.copy(busy = true)))
        assertEquals("授業時刻に更新があります", homeUpdateNotice(newer))
    }

    @Test
    fun `first downloads are not updates on home or in the status list`() {
        val notice = homeUpdateNotice(notDownloaded)
        assertNull(notice)
        assertEquals("未取得", notDownloaded.acquisitionStatus.title)
        assertNull(homeUpdateNotice(notDownloaded.copy(failed = true)))
    }
}
