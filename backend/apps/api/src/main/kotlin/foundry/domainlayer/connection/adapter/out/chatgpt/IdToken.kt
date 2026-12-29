package foundry.domainlayer.connection.adapter.out.chatgpt

import foundry.domainlayer.connection.domain.model.ConnectionException
import tools.jackson.databind.JsonNode
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.RSAPublicKeySpec
import java.time.Instant
import java.util.Base64

/** 서명, issuer, audience, 만료, nonce 를 검증한다. 공개키 방식인 RS256 과 ES256 만 받는다. */
internal fun verifyIdToken(token: String, jwks: JsonNode, issuer: String, clientId: String, nonce: String, now: Instant) {
    try {
        val parts = token.split(".")
        check(parts.size == 3, "형식")
        val header = parseJson(parts[0].decoded())
        val claims = parseJson(parts[1].decoded())
        check(header?.isObject == true && claims?.isObject == true, "형식")
        check(!header!!.has("crit"), "지원하지 않는 확장(crit)")

        val algorithm = header.text("alg")
        val signature = when (algorithm) {
            "RS256" -> Signature.getInstance("SHA256withRSA")
            "ES256" -> Signature.getInstance("SHA256withECDSAinP1363Format")
            else -> fail("지원하지 않는 알고리즘 ${algorithm?.takeIf { it.matches(Regex("[A-Za-z0-9-]{1,16}")) } ?: "(이름 없음)"}")
        }
        signature.initVerify(publicKey(jwks, algorithm, header.text("kid")))
        signature.update("${parts[0]}.${parts[1]}".toByteArray())
        check(signature.verify(parts[2].decoded()), "서명")

        check(claims!!.text("iss") == issuer, "issuer")
        val audience = claims.get("aud")
        check(
            if (audience?.isArray == true) {
                audience.any { it.isString && it.stringValue() == clientId } &&
                    (audience.size() == 1 || claims.text("azp") == clientId)
            } else {
                claims.text("aud") == clientId
            },
            "audience",
        )
        val expiresAt = claims.get("exp")?.takeIf { it.isNumber }?.asLong() ?: fail("만료 시각")
        check(now.epochSecond < expiresAt + CLOCK_SKEW_SECONDS, "만료")
        check(claims.text("nonce") == nonce, "nonce")
    } catch (e: ConnectionException) {
        throw e
    } catch (_: Exception) {
        fail("형식")
    }
}

private const val CLOCK_SKEW_SECONDS = 60

private fun publicKey(jwks: JsonNode, algorithm: String, kid: String?): PublicKey {
    val type = if (algorithm == "RS256") "RSA" else "EC"
    val candidates = jwks.get("keys")?.filter { key ->
        key.text("kty") == type && (kid == null || key.text("kid") == kid) &&
            key.text("use") in setOf(null, "sig") && key.text("alg") in setOf(null, algorithm)
    }.orEmpty()
    val key = candidates.singleOrNull() ?: fail("서명 키를 찾을 수 없음")
    if (type == "RSA") {
        val rsa = KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(key.number("n"), key.number("e"))) as RSAPublicKey
        check(rsa.modulus.bitLength() >= 2048, "너무 짧은 RSA 키")
        return rsa
    }
    check(key.text("crv") == "P-256", "지원하지 않는 곡선")
    val curve = AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }
        .getParameterSpec(ECParameterSpec::class.java)
    return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(key.number("x"), key.number("y")), curve))
}

private fun JsonNode.number(field: String) = BigInteger(1, text(field)!!.decoded())

private fun String.decoded(): ByteArray = Base64.getUrlDecoder().decode(this)

private fun check(ok: Boolean, what: String) {
    if (!ok) fail(what)
}

private fun fail(what: String): Nothing = throw ConnectionException("ID 토큰 검증에 실패했습니다: $what")
