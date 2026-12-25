package jp.n624.takupoke.core.common

import java.io.ByteArrayInputStream
import java.util.concurrent.CancellationException
import jp.n624.takupoke.core.common.BoundedHTTPResponse.CommunicationBudget
import jp.n624.takupoke.core.common.BoundedHTTPResponse.Failure
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.fail
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext

class BoundedHTTPResponseTest {
    private val body = byteArrayOf(10, 20, 30, 40)

    @Test fun declaredAndActualSizesAreLimited() {
        val source = ByteArrayInputStream(body)
        assertFailsWith<Failure.SizeExceeded> { BoundedHTTPResponse.collect(source, 200, 4) }
        assertEquals(4, source.available())
        for (declared in listOf(-1L, 1L, 3L)) {
            assertFailsWith<Failure.SizeExceeded> { BoundedHTTPResponse.collect(ByteArrayInputStream(body), declared, 3) }
        }
        assertContentEquals(body, BoundedHTTPResponse.collect(ByteArrayInputStream(body), -1, 4))
        assertEquals(0, BoundedHTTPResponse.collect(ByteArrayInputStream(ByteArray(0)), 0, 0).size)
    }

    @Test fun aCancelledReaderConsumesNothing() {
        val source = ByteArrayInputStream(body)
        assertFailsWith<CancellationException> {
            BoundedHTTPResponse.collect(source, -1, 4) { throw CancellationException() }
        }
        assertEquals(4, source.available())
    }

    @Test fun theBudgetCountsRequestsAndExcludesTheTimeBetweenThem() = runTest {
        var clock = 0.0
        val budget = CommunicationBudget(now = { clock })
        repeat(3) {
            assertEquals(1, budget.read { clock += 55; 1 })
            clock += 599
        }
        assertFailsWith<Failure.DeadlineExceeded> { budget.read { clock += 15 } }
        assertFailsWith<Failure.DeadlineExceeded> { budget.read { fail("The budget is used up") } }
        assertFailsWith<Failure.DeadlineExceeded> { CommunicationBudget(now = { clock }).read { clock += 60 } }
    }

    @Test fun aStalledTransferEndsAtTheDeadline() = runTest {
        val network = object : HttpNetwork {
            override suspend fun read(request: HttpRequest, maximum: Int): HttpResponse = awaitCancellation()
        }
        assertFailsWith<Failure.DeadlineExceeded> {
            withContext(CommunicationBudget(total = 0.05)) {
                BoundedHTTPResponse.read(HttpRequest("https://example.invalid"), network, 10)
            }
        }
    }

    @Test fun headerNamesIgnoreCase() {
        assertEquals("\"a\"", HttpResponse(200, mapOf("ETag" to "\"a\"")).header("etag"))
    }
}
