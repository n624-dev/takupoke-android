package jp.n624.takupoke.core.mapping

import jp.n624.takupoke.core.common.BoundedHTTPResponse
import jp.n624.takupoke.core.common.HttpNetwork
import jp.n624.takupoke.core.common.HttpRequest
import jp.n624.takupoke.core.common.HttpResponse
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64

/** Shows the sign-in page. */
fun interface AuthorizationBrowser {
    /** The callback address. Throws `CancellationException` when the user closes the page. */
    suspend fun authorize(url: String, state: String): String
}

/** Authorization code flow with PKCE. The token stays in memory only. Use it on one thread. */
class MappingOIDC(private val browser: AuthorizationBrowser) {
    private var cachedToken: MappingAccessTokenCache? = null
    private var active = false

    @Serializable
    private class TokenResponse(
        @SerialName("access_token") val accessToken: String,
        @SerialName("token_type") val tokenType: String,
        @SerialName("expires_in") @Serializable(with = WireInt::class) val expiresIn: Int,
        val scope: String,
        @SerialName("id_token") val idToken: String,
    )

    suspend fun accessToken(network: HttpNetwork, selection: AccountDataSelection = AccountDataSelection.all): String {
        if (!selection.isValid || active) throw MappingError.Authentication()
        currentCoroutineContext().ensureActive()
        val requiredScopes = scopes(selection.scope)
        cachedToken?.usableToken(requiredScopes, Instant.now())?.let { return it }
        cachedToken = null
        active = true
        try {
            return authorize(network, selection, requiredScopes)
        } finally {
            active = false
        }
    }

    internal fun reject(token: String) {
        if (cachedToken?.matches(token) == true) cachedToken = null
    }

    /** Forgets the token. A running sign-in is cancelled with its coroutine. */
    fun cancel() {
        cachedToken = null
    }

    private suspend fun authorize(network: HttpNetwork, selection: AccountDataSelection, requiredScopes: Set<String>): String {
        val verifier = randomURLToken()
        val state = randomURLToken()
        val nonce = randomURLToken()
        val url = authorizationURL(selection, state, nonce, challenge(verifier))
        val callback = withTimeoutOrNull(SIGN_IN_LIMIT_MILLIS) { browser.authorize(url, state) }
            ?: throw MappingError.AuthenticationTimedOut()
        val code = authorizationCode(callback, state)

        val form = listOf(
            "grant_type" to "authorization_code",
            "code" to code,
            "client_id" to CLIENT_ID,
            "redirect_uri" to REDIRECT_URI,
            "code_verifier" to verifier,
        ).joinToString("&") { (name, value) -> "$name=${URLEncoder.encode(value, "UTF-8")}" }
        val request = HttpRequest(
            url = "$ISSUER/oauth/token",
            headers = mapOf("Content-Type" to "application/x-www-form-urlencoded", "Accept" to "application/json"),
            method = "POST",
            body = form.encodeToByteArray(),
        )
        val requestedAt = Instant.now()
        val token = tokenResponse(fetch(request, network))
        val accepted = token.tokenType == "Bearer" && token.expiresIn in 1..600 &&
            scopes(token.scope) == requiredScopes && token.accessToken.isNotEmpty()
        if (!accepted) throw MappingError.Authentication()

        val verification = MappingIDTokenVerification(
            token.idToken, ISSUER, CLIENT_ID, nonce, selection, now = System.currentTimeMillis() / 1000.0,
        )
        val keys = fetch(HttpRequest("$ISSUER/oauth/jwks", mapOf("Accept" to "application/json")), network)
        if (keys.statusCode != 200) throw MappingError.Authentication()
        verification.verifySignature(keys.body)
        currentCoroutineContext().ensureActive()
        cachedToken = MappingAccessTokenCache(token.accessToken, requiredScopes, requestedAt.plusSeconds(token.expiresIn.toLong()))
        return token.accessToken
    }

    private fun tokenResponse(response: HttpResponse): TokenResponse {
        if (response.statusCode != 200) throw MappingError.Authentication()
        return try {
            wireJson.decodeFromString(TokenResponse.serializer(), response.body.decodeToString())
        } catch (_: IllegalArgumentException) {
            throw MappingError.Authentication()
        }
    }

    private suspend fun fetch(request: HttpRequest, network: HttpNetwork): HttpResponse {
        val response = try {
            BoundedHTTPResponse.read(request, network, MAXIMUM_BYTES)
        } catch (failure: BoundedHTTPResponse.Failure) {
            throw failure
        } catch (_: IOException) {
            currentCoroutineContext().ensureActive()
            throw MappingError.AuthenticationNetwork()
        }
        if (response.statusCode == 429 || response.statusCode in 500..599) throw MappingError.AuthenticationNetwork()
        return response
    }

    companion object {
        const val ISSUER = "https://takuma-gakunin.n624.jp"
        const val CLIENT_ID = "takupoke-android"
        const val REDIRECT_SCHEME = "jp.n624.takupoke.android"
        const val REDIRECT_URI = "$REDIRECT_SCHEME:/oauth/callback"
        private const val SIGN_IN_LIMIT_MILLIS = 600_000L
        private const val MAXIMUM_BYTES = 64 * 1024

        private fun scopes(value: String): Set<String> = value.split(" ").filter { it.isNotEmpty() }.toSet()

        internal fun authorizationURL(selection: AccountDataSelection, state: String, nonce: String, challenge: String): String {
            val items = buildList {
                add("response_type" to "code")
                add("client_id" to CLIENT_ID)
                add("redirect_uri" to REDIRECT_URI)
                add("scope" to selection.scope)
                add("state" to state)
                add("nonce" to nonce)
                add("code_challenge" to challenge)
                add("code_challenge_method" to "S256")
                if (selection.permitsSchoolNetwork) add("acr_values" to AccountDataSelection.STANDARD)
            }
            return "$ISSUER/oauth/authorize?" + items.joinToString("&") { (name, value) ->
                name + "=" + URLEncoder.encode(value, "UTF-8").replace("+", "%20")
            }
        }

        /** Route both success and error callbacks only to the sign-in that opened the page. */
        fun matchesCallback(callback: String, state: String): Boolean = callbackItems(callback, state) != null

        internal fun authorizationCode(callback: String, state: String): String {
            val items = callbackItems(callback, state) ?: throw MappingError.Authentication()
            if ("error" in items) throw MappingError.Authentication()
            return items["code"]?.singleOrNull()?.takeIf { it.isNotEmpty() } ?: throw MappingError.Authentication()
        }

        private fun callbackItems(callback: String, state: String): Map<String, List<String>>? {
            if (callback.substringBefore('?') != REDIRECT_URI) return null
            val uri = try {
                URI(callback)
            } catch (_: URISyntaxException) {
                return null
            }
            if (uri.rawFragment != null) return null
            fun decode(value: String) = URLDecoder.decode(value.replace("+", "%2B"), "UTF-8")
            val items = try {
                uri.rawQuery.orEmpty().split("&").groupBy(
                    { decode(it.substringBefore("=")) }, { decode(it.substringAfter("=", "")) },
                )
            } catch (_: IllegalArgumentException) {
                return null
            }
            return items.takeIf { it["state"] == listOf(state) }
        }

        internal fun challenge(verifier: String): String =
            base64URL(MessageDigest.getInstance("SHA-256").digest(verifier.encodeToByteArray()))

        private fun randomURLToken(): String = base64URL(ByteArray(32).also { SecureRandom().nextBytes(it) })

        private fun base64URL(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }
}
