package jp.n624.takupoke.core.mapping

import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.math.BigInteger
import java.time.Instant
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Signs made-up ID tokens with a key made in the test. */
internal class FictionalIssuer {
    val keyPair: KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    fun token(claims: Row, header: Row = emptyMap()): String {
        val fields = mapOf("alg" to "ES256", "typ" to "JWT", "kid" to "fictional-key") + header
        val signing = listOf(fields, claims).joinToString(".") { encode(json(it).toString().encodeToByteArray()) }
        val der = Signature.getInstance("SHA256withECDSA").run {
            initSign(keyPair.private)
            update(signing.encodeToByteArray())
            sign()
        }
        return signing + "." + encode(rawSignature(der))
    }

    fun keys(changes: Row = emptyMap()): ByteArray {
        val point = (keyPair.public as ECPublicKey).w
        val key = mapOf(
            "kid" to "fictional-key", "kty" to "EC", "crv" to "P-256", "alg" to "ES256", "use" to "sig",
            "x" to encode(fixed(point.affineX)), "y" to encode(fixed(point.affineY)),
        )
        return json(mapOf("keys" to listOf(key + changes))).toString().encodeToByteArray()
    }

    private fun encode(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun fixed(value: BigInteger): ByteArray {
        val bytes = value.toByteArray().dropWhile { it == 0.toByte() }
        return ByteArray(32 - bytes.size) + bytes
    }

    /** SEQUENCE { INTEGER r, INTEGER s } to the two 32-byte numbers of a JWT. */
    private fun rawSignature(der: ByteArray): ByteArray {
        val r = der.copyOfRange(4, 4 + der[3])
        val s = der.copyOfRange(6 + der[3], der.size)
        return fixed(BigInteger(r)) + fixed(BigInteger(s))
    }
}

class MappingIDTokenVerificationTest {
    private val signer = FictionalIssuer()
    private val issuer = "https://auth.example.invalid"
    private val now = 10_000
    private val base: Row = mapOf(
        "iss" to issuer, "aud" to "fictional-client", "nonce" to "fictional-nonce", "sub" to "fictional-subject",
        "acr" to "urn:takunin:assurance:strict", "amr" to listOf("microsoft"), "iat" to now, "exp" to now + 600,
    )

    private fun check(jwt: String) = MappingIDTokenVerification(
        jwt, issuer, "fictional-client", "fictional-nonce", AccountDataSelection.all, now.toDouble(),
    )

    @Test fun claimsClockAndRealSignatureAreCheckedSeparately() {
        val verified = check(signer.token(base))
        verified.verifySignature(signer.keys())
        check(signer.token(base + mapOf("iat" to now + 30))).verifySignature(signer.keys())
        val invalidClaims = listOf<Row>(
            mapOf("iss" to "https://other.example.invalid"), mapOf("aud" to "other"), mapOf("nonce" to "other"),
            mapOf("sub" to ""), mapOf("exp" to now), mapOf("exp" to now + 601), mapOf("iat" to now + 31),
            mapOf("iat" to now + 30, "exp" to now + 30), mapOf("amr" to listOf("school_network")),
        )
        for (claims in invalidClaims) {
            assertFailsWith<MappingError.Authentication>("$claims") { check(signer.token(base + claims)) }
        }
        for (header in listOf(mapOf("alg" to "HS256"), mapOf("typ" to "other"), mapOf("kid" to ""))) {
            assertFailsWith<MappingError.Authentication>("$header") { check(signer.token(base, header)) }
        }
        assertFailsWith<MappingError.Authentication> { check("fictional.malformed") }
        val wrongKeys = listOf(
            "{}".encodeToByteArray(), "fictional".encodeToByteArray(), signer.keys(mapOf("kid" to "other")),
            signer.keys(mapOf("x" to "AA")), FictionalIssuer().keys(),
        )
        for (keys in wrongKeys) assertFailsWith<MappingError.Authentication> { verified.verifySignature(keys) }
        val incorrectSignature = check(FictionalIssuer().token(base))
        assertFailsWith<MappingError.Authentication> { incorrectSignature.verifySignature(signer.keys()) }
    }

    /** r and s sometimes start with a zero byte, which the two signature formats write differently. */
    @Test fun everySignatureOfTheRightKeyIsAccepted() {
        repeat(600) { check(signer.token(base + mapOf("sub" to "fictional-$it"))).verifySignature(signer.keys()) }
    }

    @Test fun accessTokenCacheKeepsScopeAndExpirySeparate() {
        val now = Instant.ofEpochSecond(100)
        val cache = MappingAccessTokenCache("fictional-token", setOf("links.read", "mapping.read"), now.plusSeconds(31))
        assertEquals("fictional-token", cache.usableToken(setOf("links.read"), now))
        assertNull(cache.usableToken(setOf("links.read", "other.read"), now))
        assertNull(cache.usableToken(setOf("links.read"), now.plusSeconds(1)))
        assertNull(cache.usableToken(setOf("links.read"), now.plusSeconds(32)))
    }

    @Test fun allPrivateResourceCombinationsUseOneAppropriateAuthentication() {
        // links = 1, mappings = 2, times = 4, syllabus = 8 (served with the links permission).
        for (mask in 0..<16) {
            val selection = AccountDataSelection(mask)
            val linksOnly = mask in listOf(1, 8, 9)
            assertEquals(linksOnly, selection.permitsSchoolNetwork)
            assertEquals(mask and 9 != 0, "links.read" in selection.scope)
            assertEquals(mask and 6 != 0, "mapping.read" in selection.scope)
            assertTrue(selection.acceptsAssurance("urn:takunin:assurance:strict", listOf("microsoft")))
            assertEquals(linksOnly, selection.acceptsAssurance("urn:takunin:assurance:standard", listOf("school_network")))
            assertFalse(selection.acceptsAssurance("urn:takunin:assurance:standard", listOf("microsoft")))
        }
    }
}
