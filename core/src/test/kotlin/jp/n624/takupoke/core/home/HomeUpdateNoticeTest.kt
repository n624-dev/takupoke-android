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
    fun `the first download is offered only for lesson times`() {
        val notice = homeUpdateNotice(notDownloaded, notDownloaded, notDownloaded, notDownloaded)
        assertEquals("授業時刻に更新があります", notice)
    }
}
