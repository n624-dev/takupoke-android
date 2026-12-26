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
    fun `names the data with a newer version in a fixed order`() {
        assertNull(homeUpdateNotice(same, same, same, same))
        assertEquals("一覧・シラバスに更新があります", homeUpdateNotice(newer, same, same, newer))
        assertEquals("一覧・名称データ・授業時刻・シラバスに更新があります", homeUpdateNotice(newer, newer, newer, newer))
    }

    @Test
    fun `first downloads are not updates on home or in the status list`() {
        val notice = homeUpdateNotice(notDownloaded, notDownloaded, notDownloaded, notDownloaded)
        assertNull(notice)
        assertEquals("未取得", notDownloaded.acquisitionStatus.title)
        assertEquals("一覧に更新があります", homeUpdateNotice(newer, notDownloaded, notDownloaded, notDownloaded))
    }
}
