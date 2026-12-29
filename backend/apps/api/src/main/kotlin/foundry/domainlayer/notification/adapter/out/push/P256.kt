package foundry.domainlayer.notification.adapter.out.push

import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPrivateKeySpec
import java.security.spec.ECPublicKeySpec
import java.util.Base64

private const val COORDINATE_BYTES = 32

/** 압축하지 않은 점의 첫 바이트. */
private const val UNCOMPRESSED: Byte = 4

/** 웹 푸시와 VAPID 가 쓰는 P-256 키. 문자열은 패딩 없는 base64url 이다. 예외 메시지에 받은 값을 적지 않는다. */
internal object P256 {
    private val name = ECGenParameterSpec("secp256r1")
    private val parameters: ECParameterSpec =
        AlgorithmParameters.getInstance("EC").apply { init(name) }.getParameterSpec(ECParameterSpec::class.java)
    private val keys = KeyFactory.getInstance("EC")

    fun text(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    fun bytes(text: String): ByteArray = Base64.getUrlDecoder().decode(text)

    fun generate(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(name) }.generateKeyPair()

    /**
     * 65바이트 점을 읽는다. JDK 는 곡선 밖의 점도 받아들이고 ECDH 를 할 때에야 거절하므로 여기서 확인한다.
     * @throws IllegalArgumentException 형식이 다르거나 곡선 밖의 점이다
     */
    fun publicKey(raw: ByteArray): ECPublicKey {
        require(raw.size == 1 + 2 * COORDINATE_BYTES && raw[0] == UNCOMPRESSED) { "P-256 공개 키가 아닙니다" }
        val x = BigInteger(1, raw.copyOfRange(1, 1 + COORDINATE_BYTES))
        val y = BigInteger(1, raw.copyOfRange(1 + COORDINATE_BYTES, raw.size))
        val curve = parameters.curve
        val p = (curve.field as ECFieldFp).p
        val onCurve = (y * y - (x * x * x + curve.a * x + curve.b)).mod(p) == BigInteger.ZERO
        require(x < p && y < p && onCurve) { "P-256 곡선 위의 점이 아닙니다" }
        return keys.generatePublic(ECPublicKeySpec(ECPoint(x, y), parameters)) as ECPublicKey
    }

    /** @throws IllegalArgumentException 32바이트가 아니거나 쓸 수 없는 값이다 */
    fun privateKey(raw: ByteArray): ECPrivateKey {
        val s = BigInteger(1, raw)
        require(raw.size == COORDINATE_BYTES && s.signum() > 0 && s < parameters.order) { "P-256 개인 키가 아닙니다" }
        return keys.generatePrivate(ECPrivateKeySpec(s, parameters)) as ECPrivateKey
    }

    fun raw(key: ECPublicKey): ByteArray =
        byteArrayOf(UNCOMPRESSED) + coordinate(key.w.affineX) + coordinate(key.w.affineY)

    /** BigInteger 는 앞의 0 을 빼거나 부호 바이트를 더한다. */
    private fun coordinate(value: BigInteger): ByteArray {
        val bytes = value.toByteArray()
        return ByteArray(maxOf(COORDINATE_BYTES - bytes.size, 0)) + bytes.takeLast(COORDINATE_BYTES)
    }
}
