package foundry

import foundry.adapter.push.P256
import foundry.adapter.push.WebPushEncryption
import foundry.support.TestDevice
import foundry.support.offCurve
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.security.KeyPair

/** P3-09: 기기만 풀 수 있게 암호화한다. 값은 RFC 8291 부록 A 의 공개 시험 벡터다. */
class WebPushEncryptionTest {
    private val plaintext = "When I grow up, I want to be a watermelon".toByteArray()
    private val devicePublic = "BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4"
    private val auth = "BTBZMqHH6r4Tts7J_aSIgg"
    private val senderPublic =
        P256.bytes("BP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A8")
    private val senderPrivate = P256.bytes("yfWPiYE-n46HLnH0KqZOF1fJJU3MYrct3AELtAQ-oRw")
    private val salt = P256.bytes("DGv6ra1nlYgDCS1FRnbzlw")
    private val encrypted = "DGv6ra1nlYgDCS1FRnbzlwAAEABBBP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6Tlz" +
        "AC8wEqKK6PBru3jl7A_yl95bQpu6cVPTpK4Mqgkf1CXztLVBSt2Ks3oZwbuwXPXLWyouBWLVWGNWQexSgSxsj_Qulcy4a-fN"

    @Test
    fun `result matches the rfc vector`() {
        val sender = KeyPair(P256.publicKey(senderPublic), P256.privateKey(senderPrivate))
        val body = WebPushEncryption.encrypt(plaintext, P256.bytes(devicePublic), P256.bytes(auth), sender, salt)
        assertEquals(encrypted, P256.text(body))
    }

    /** 테스트가 쓰는 받는 쪽 구현도 같은 벡터로 확인한다. */
    @Test
    fun `test device opens the rfc vector`() {
        val private = P256.privateKey(P256.bytes("q1dXpw3UpT5VOmu_cf_v6ih07Aems3njxI-JWgLcM94"))
        val device = TestDevice(private, P256.bytes(devicePublic), P256.bytes(auth))
        assertArrayEquals(plaintext, device.decrypt(P256.bytes(encrypted)))
    }

    @Test
    fun `every message uses a new key and only its device opens it`() {
        val (device, other) = List(2) { TestDevice.random() }
        val bodies = List(20) { WebPushEncryption.encrypt(plaintext, device.p256dh, device.auth) }
        bodies.forEach { assertArrayEquals(plaintext, device.decrypt(it)) }
        assertEquals(20, bodies.map { P256.text(it.copyOf(16)) }.toSet().size, "salt")
        assertEquals(20, bodies.map { P256.text(it.copyOfRange(21, 86)) }.toSet().size, "임시 공개 키")
        assertThrows(Exception::class.java) { other.decrypt(bodies.first()) }
        assertFalse("watermelon" in String(bodies.first(), Charsets.ISO_8859_1))
    }

    /** JDK 의 KeyFactory 는 이 점을 받아들인다. */
    @Test
    fun `points outside the curve are rejected`() {
        val device = TestDevice.random()
        val broken = listOf(offCurve(device.p256dh), P256.text(ByteArray(65).also { it[0] = 4 }), device.p256dh.dropLast(4))
        broken.forEach {
            assertThrows(IllegalArgumentException::class.java) { WebPushEncryption.encrypt(plaintext, it, device.auth) }
        }
    }

    /** 좌표 앞이 0 인 키도 65바이트로 적는다. 256개에 하나꼴이라 임의 키 하나로는 드러나지 않는다. */
    @Test
    fun `raw public key keeps its length`() {
        repeat(600) {
            val device = TestDevice.random()
            assertEquals(87, device.p256dh.length)
            P256.publicKey(P256.bytes(device.p256dh))
        }
    }
}
