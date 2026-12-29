package jp.n624.takupoke.core.mapping

import jp.n624.takupoke.core.common.HttpNetwork
import jp.n624.takupoke.core.common.HttpResponse
import jp.n624.takupoke.core.common.MemoryDocumentStore
import jp.n624.takupoke.core.times.TimetableTimesError
import jp.n624.takupoke.core.times.TimetableTimesModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.net.URI
import java.net.URLDecoder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun query(url: String): Map<String, String> = URI(url).rawQuery.split("&").associate {
    it.substringBefore("=") to URLDecoder.decode(it.substringAfter("="), "UTF-8")
}

@OptIn(ExperimentalCoroutinesApi::class)
class AccountDataModelTest {
    private class Source(private val failure: Exception? = null, private val newer: Boolean = true) : AccountDataSource {
        override val busy = false
        var token: String? = null
        var reported: Throwable? = null

        override suspend fun revision(): MappingRevisionResult =
            if (newer) MappingRevisionResult.Available(fictionalRevision) else MappingRevisionResult.Unchanged

        override suspend fun download(token: String, revision: String, network: HttpNetwork) {
            failure?.let { throw it }
            this.token = token
        }

        override fun report(error: Throwable) {
            if (error !is CancellationException) reported = error
        }
    }

    private val issuer = FictionalIssuer()
    private val signIns = mutableListOf<Map<String, String>>()
    private var grantedScope: String? = null
    private val network = StubNetwork { request ->
        if (request.path == "/oauth/jwks") return@StubNetwork HttpResponse(200, body = issuer.keys())
        val now = System.currentTimeMillis() / 1000
        val asked = signIns.last()
        val claims = mapOf(
            "iss" to MappingOIDC.ISSUER, "aud" to MappingOIDC.CLIENT_ID, "nonce" to asked.getValue("nonce"), "sub" to "fictional-subject",
            "acr" to AccountDataSelection.STRICT, "amr" to listOf("microsoft"), "iat" to now, "exp" to now + 600,
        )
        val answer = mapOf(
            "access_token" to "fictional-token", "token_type" to "Bearer", "expires_in" to 600,
            "scope" to (grantedScope ?: asked.getValue("scope")), "id_token" to issuer.token(claims),
        )
        HttpResponse(200, body = json(answer).toString().encodeToByteArray())
    }

    private fun TestScope.account(browser: AuthorizationBrowser = AuthorizationBrowser { url, state ->
        signIns += query(url)
        assertEquals(state, signIns.last()["state"])
        "${MappingOIDC.REDIRECT_URI}?code=fictional-code&state=${signIns.last()["state"]}"
    }) = AccountDataModel(backgroundScope, browser, network)

    @Test fun oneSignInSuppliesOnlyLessonTimesAndFailuresStayIndependent() = runTest {
        val times = Source()
        val unchanged = Source(newer = false)
        val account = account()
        assertNotNull(account.refresh(times)).join()
        assertEquals(1, signIns.size)
        assertEquals("openid mapping.read", signIns[0]["scope"])
        assertFalse("acr_values" in signIns[0])
        assertEquals(listOf("/oauth/token", "/oauth/jwks"), network.requests.map { it.path })
        assertEquals("fictional-token", times.token)
        assertNotNull(account.refresh(unchanged)).join()
        assertNull(unchanged.token)
        assertNull(unchanged.reported)
        val failed = Source(failure = MappingError.ChangedDuringDownload())
        assertNotNull(account.refresh(failed)).join()
        assertIs<MappingError.ChangedDuringDownload>(failed.reported)
        assertEquals(1, signIns.size)
        assertNull(times.reported)
        assertNull(failed.token)
        assertFalse(account.busy.value)
        val form = query("https://example.invalid/?" + network.requests.first().body!!.decodeToString())
        assertEquals("takupoke-android", form["client_id"])
        assertEquals(signIns[0]["code_challenge"], MappingOIDC.challenge(form.getValue("code_verifier")))
    }

    @Test fun onlyARejectedTokenRequiresSignInOnTheNextManualDownload() = runTest {
        val issuerAnswer = network.answer
        var status = 503
        var revisionStatus = 200
        network.answer = { request ->
            when (request.path) {
                "/timetable-times-revision" -> HttpResponse(revisionStatus, mapOf("ETag" to "\"$fictionalRevision\""))
                "/timetable-times" -> {
                    assertEquals("Bearer fictional-token", request.headers["Authorization"])
                    HttpResponse(status)
                }
                else -> issuerAnswer(request)
            }
        }
        val account = account()
        val model = TimetableTimesModel(MemoryDocumentStore(), backgroundScope, network, storage = StandardTestDispatcher(testScheduler))
        suspend fun download() {
            assertNotNull(account.refresh(model)).join()
            assertTrue(model.state.value.failed)
        }
        download()
        assertEquals(1, signIns.size)
        revisionStatus = 403
        download()
        assertEquals(TimetableTimesError.Unavailable().message, model.state.value.message)
        revisionStatus = 200
        status = 403
        download()
        assertEquals(1, signIns.size)
        assertEquals(TimetableTimesError.Authentication().message, model.state.value.message)
        status = 401
        download()
        assertEquals(2, signIns.size)
        download()
        assertEquals(3, signIns.size)
        assertEquals(4, network.requests.count { it.path == "/timetable-times" })
    }

    @Test fun missingOrExtraScopesRejectTheLessonTimesDownload() = runTest {
        for (scope in listOf("openid", "openid mapping.read links.read")) {
            grantedScope = scope
            val times = Source()
            assertNotNull(account().refresh(times)).join()
            assertIs<MappingError.Authentication>(times.reported)
            assertNull(times.token)
        }
    }

    @Test fun waitingTooLongAndCancellingAreDifferent() = runTest {
        val waiting = account { _, _ -> awaitCancellation() }
        val timedOut = Source()
        assertNotNull(waiting.refresh(timedOut)).join()
        assertIs<MappingError.AuthenticationTimedOut>(timedOut.reported)
        val cancelled = Source()
        assertNotNull(waiting.refresh(cancelled))
        runCurrent()
        assertTrue(waiting.busy.value)
        assertNull(waiting.refresh(cancelled))
        waiting.cancel()
        runCurrent()
        assertFalse(waiting.busy.value)
        assertNull(cancelled.reported)
    }

    @Test fun lessonTimesRequireMicrosoft() {
        val items = query(MappingOIDC.authorizationURL(AccountDataSelection.times, "fictional-state", "fictional-nonce", "fictional"))
        assertEquals("openid mapping.read", items["scope"])
        assertNull(items["acr_values"])
        assertEquals("S256", items["code_challenge_method"])
        assertEquals(MappingOIDC.REDIRECT_URI, items["redirect_uri"])
    }

    @Test fun lateCallbacksDoNotBelongToANewerSignIn() {
        val callback = MappingOIDC.REDIRECT_URI
        for (response in listOf("code=returned", "error=access_denied")) {
            assertFalse(MappingOIDC.matchesCallback("$callback?$response&state=old", "new"))
            assertFalse(MappingOIDC.matchesCallback("$callback?$response&state=old&state=new", "new"))
            assertFalse(MappingOIDC.matchesCallback("$callback/extra?$response&state=new", "new"))
            assertFalse(MappingOIDC.matchesCallback("$callback?$response&state=new#part", "new"))
            assertTrue(MappingOIDC.matchesCallback("$callback?$response&state=new", "new"))
        }
    }

    @Test fun replayCannotExchangeAnAlreadyConsumedCode() = runTest {
        var consumed: String? = null
        val auth = MappingOIDC { url, state ->
            signIns += query(url)
            consumed ?: "${MappingOIDC.REDIRECT_URI}?code=fictional-code&state=$state".also { consumed = it }
        }
        assertEquals("fictional-token", auth.accessToken(network))
        assertEquals(listOf("/oauth/token", "/oauth/jwks"), network.requests.map { it.path })
        auth.cancel()
        assertFailsWith<MappingError.Authentication> { auth.accessToken(network) }
        assertEquals(2, signIns.size)
        assertEquals(2, network.requests.size)
    }

    @Test fun invalidCallbacksNeverReachTheNetwork() = runTest {
        val invalid = listOf<(String) -> String>(
            { "code=c&state=wrong" },
            { "code=c&state=$it&state=$it" },
            { "code=c&code=d&state=$it" },
            { "code=c&state=$it&error=access_denied" },
        )
        for (response in invalid) {
            val auth = MappingOIDC { url, state ->
                signIns += query(url)
                "${MappingOIDC.REDIRECT_URI}?${response(state)}"
            }
            assertFailsWith<MappingError.Authentication> { auth.accessToken(network) }
            assertTrue(network.requests.isEmpty())
        }
    }

    @Test fun onlyTheExpectedCallbackIsAccepted() {
        val callback = MappingOIDC.REDIRECT_URI
        assertEquals("a+b", MappingOIDC.authorizationCode("$callback?code=a+b&state=s", "s"))
        for (wrong in listOf(
            "$callback?code=c&state=other", "$callback?code=c", "$callback?state=s", "$callback?code=&state=s",
            "$callback?code=c&code=d&state=s", "$callback?code=c&state=s&state=s", "$callback?code=c&state=s&error=access_denied",
            "$callback?code=c&state=s#part", "https://example.invalid/oauth/callback?code=c&state=s",
            "jp.n624.takupoke.android://host/oauth/callback?code=c&state=s", "jp.n624.takupoke.android:/other?code=c&state=s", "not a url",
        )) {
            assertFailsWith<MappingError.Authentication>(wrong) { MappingOIDC.authorizationCode(wrong, "s") }
        }
    }
}
