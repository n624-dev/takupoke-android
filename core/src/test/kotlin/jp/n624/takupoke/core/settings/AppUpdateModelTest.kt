package jp.n624.takupoke.core.settings

import java.io.IOException
import jp.n624.takupoke.core.common.HttpNetwork
import jp.n624.takupoke.core.common.HttpRequest
import jp.n624.takupoke.core.common.HttpResponse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking

class AppUpdateModelTest {
    private val page = "https://github.com/n624-dev/takupoke-android/releases/tag/v0.3.0"
    private val body = """{"tag_name":"v0.3.0","html_url":"$page"}"""

    private class FakeNetwork(val answer: () -> HttpResponse) : HttpNetwork {
        val requests = mutableListOf<String>()
        override suspend fun read(request: HttpRequest, maximum: Int): HttpResponse {
            requests += request.url
            return answer()
        }
    }

    private fun check(installed: String, answer: () -> HttpResponse): AppUpdateModel.State = runBlocking {
        val network = FakeNetwork(answer)
        val model = AppUpdateModel(installed, network)
        assertEquals(emptyList(), network.requests)
        model.check()
        assertEquals(listOf(AppRelease.API_URL), network.requests)
        model.state.value
    }

    private fun published() = HttpResponse(200, body = body.encodeToByteArray())

    @Test fun offersOnlyANewerVersion() {
        assertEquals(AppUpdateModel.State.Available(AppRelease("0.3.0", page)), check("0.2.9") { published() })
        assertEquals(AppUpdateModel.State.Latest, check("0.3.0") { published() })
        assertEquals(AppUpdateModel.State.Latest, check("0.4.0") { published() })
    }

    @Test fun reportsMissingReleasesAndFailures() {
        assertEquals(AppUpdateModel.State.NotPublished, check("0.1.0") { HttpResponse(404) })
        assertEquals(AppUpdateModel.State.Failed, check("0.1.0") { HttpResponse(403) })
        assertEquals(AppUpdateModel.State.Failed, check("0.1.0") { HttpResponse(200, body = "{}".encodeToByteArray()) })
        assertEquals(AppUpdateModel.State.Failed, check("0.1.0") { throw IOException("offline") })
    }

    @Test fun cancellingRestoresTheEarlierState() {
        val model = AppUpdateModel("0.1.0", FakeNetwork { throw CancellationException("stopped") })
        assertFailsWith<CancellationException> { runBlocking { model.check() } }
        assertEquals(AppUpdateModel.State.Unchecked, model.state.value)
    }
}
