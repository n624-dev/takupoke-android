package jp.n624.takupoke.core.mapping

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.time.Instant
import java.util.Base64

/** Claim checks run before fetching keys. Only a verified signature permits use. */
class MappingIDTokenVerification(
    jwt: String,
    issuer: String,
    clientID: String,
    nonce: String,
    selection: AccountDataSelection,
    now: Double,
) {
    private val kid: String
    private val signatureBytes: ByteArray
    private val signingInput: ByteArray

    init {
        val parts = jwt.split(".")
        require(parts.size == 3)
        val header = jsonObject(decodeURL(parts[0]))
        val payload = jsonObject(decodeURL(parts[1]))
        require(header.text("alg") == "ES256" && header.text("typ") == "JWT")
        kid = header.text("kid").orEmpty()
        require(kid.isNotEmpty())
        require(payload.text("iss") == issuer && payload.text("aud") == clientID && payload.text("nonce") == nonce)
        require(!payload.text("sub").isNullOrEmpty())
        val amr = (payload["amr"] as? JsonArray)?.map { it.text() ?: throw MappingError.Authentication() }
        require(selection.acceptsAssurance(payload.text("acr").orEmpty(), amr.orEmpty()))
        val expires = payload.number("exp")
        val issued = payload.number("iat")
        require(expires > now && issued <= now + 30 && expires > issued && expires - issued <= 600)
        signatureBytes = decodeURL(parts[2])
        signingInput = "${parts[0]}.${parts[1]}".encodeToByteArray()
    }

    /** [bytes] is the issuer's key set. */
    fun verifySignature(bytes: ByteArray) {
        val expected = mapOf("kid" to kid, "kty" to "EC", "crv" to "P-256", "alg" to "ES256", "use" to "sig")
        val key = (jsonObject(bytes)["keys"] as? JsonArray)?.filterIsInstance<JsonObject>()
            ?.firstOrNull { key -> expected.all { (name, value) -> key.text(name) == value } }
            ?: throw MappingError.Authentication()
        val x = decodeURL(key.text("x").orEmpty())
        val y = decodeURL(key.text("y").orEmpty())
        require(x.size == 32 && y.size == 32 && signatureBytes.size == 64)
        val valid = try {
            Signature.getInstance("SHA256withECDSA").run {
                initVerify(publicKey(x, y))
                update(signingInput)
                verify(derSignature(signatureBytes))
            }
        } catch (_: GeneralSecurityException) {
            false
        }
        require(valid)
    }

    private companion object {
        fun require(condition: Boolean) {
            if (!condition) throw MappingError.Authentication()
        }

        fun decodeURL(value: String): ByteArray = try {
            Base64.getUrlDecoder().decode(value)
        } catch (_: IllegalArgumentException) {
            throw MappingError.Authentication()
        }

        fun jsonObject(bytes: ByteArray): JsonObject {
            val value = try {
                wireJson.parseToJsonElement(bytes.decodeToString())
            } catch (_: IllegalArgumentException) {
                null
            }
            return value as? JsonObject ?: throw MappingError.Authentication()
        }

        fun JsonElement.text(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

        fun JsonObject.text(name: String): String? = get(name)?.text()

        fun JsonObject.number(name: String): Double =
            (get(name) as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull ?: throw MappingError.Authentication()

        fun publicKey(x: ByteArray, y: ByteArray): PublicKey {
            val curve = AlgorithmParameters.getInstance("EC").run {
                init(ECGenParameterSpec("secp256r1"))
                getParameterSpec(ECParameterSpec::class.java)
            }
            return KeyFactory.getInstance("EC")
                .generatePublic(ECPublicKeySpec(ECPoint(BigInteger(1, x), BigInteger(1, y)), curve))
        }

        /** JWT stores r and s as two 32-byte numbers; the platform expects them as an ASN.1 sequence. */
        fun derSignature(raw: ByteArray): ByteArray {
            val numbers = listOf(raw.copyOfRange(0, 32), raw.copyOfRange(32, 64)).map { bytes ->
                val value = BigInteger(1, bytes).toByteArray()
                byteArrayOf(2, value.size.toByte()) + value
            }
            val content = numbers[0] + numbers[1]
            return byteArrayOf(0x30, content.size.toByte()) + content
        }
    }
}

class MappingAccessTokenCache(private val value: String, private val scopes: Set<String>, private val expiresAt: Instant) {
    internal fun matches(token: String) = value == token

    fun usableToken(required: Set<String>, now: Instant): String? =
        value.takeIf { expiresAt > now.plusSeconds(30) && scopes.containsAll(required) }
}
