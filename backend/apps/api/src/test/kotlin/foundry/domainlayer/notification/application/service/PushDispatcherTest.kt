package foundry.domainlayer.notification.application.service

import foundry.domainlayer.notification.adapter.out.push.VapidSigner
import foundry.domainlayer.notification.adapter.out.push.WebPushGateway
import foundry.domainlayer.notification.application.port.out.PushGateway
import foundry.domainlayer.notification.application.port.out.PushOutcome
import foundry.domainlayer.notification.domain.model.DeliveryStatus
import foundry.domainlayer.notification.domain.model.NotificationKind
import foundry.domainlayer.notification.domain.model.QuietHours
import foundry.support.FakePushServer
import foundry.support.MemoryPushStore
import foundry.support.TestDevice
import foundry.support.TestVapid
import foundry.support.answer
import foundry.support.message
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch

private val CLAIM_TTL = Duration.ofSeconds(60)

/** P3-08: 실제 게이트웨이와 가짜 푸시 서비스로 한 건씩 보낸다. DB 의 claim 은 [PushDeliveryPostgresTest] 가 본다. */
@ExtendWith(OutputCaptureExtension::class)
class PushDispatcherTest {
    private val server = FakePushServer()
    private val device = TestDevice.random()
    private val vapid = TestVapid()
    private val signer = VapidSigner(vapid.publicKey, vapid.privateKey, vapid.subject)
    private val store = MemoryPushStore(device.target(server.endpoint()), signer.keyId)

    @AfterEach
    fun close() = server.close()

    @Test
    fun `an accepted push is sent once`() {
        assertTrue(store.dispatch())
        assertEquals(DeliveryStatus.SENT, store.status)
        assertFalse(store.dispatch(), "끝난 전송은 다시 잡히지 않는다")
        val message = server.received.single().message(device)
        assertEquals("${store.notificationId}", message["id"].asString())
        assertEquals("86400", server.received.single().header("TTL"))
    }

    @Test
    fun `an ended subscription is removed`() {
        server.answer = { it.answer(410) }
        assertTrue(store.dispatch())
        assertFalse(store.subscribed)
        assertFalse(store.dispatch())
        assertEquals(1, server.received.size)
    }

    /** 서버 설정이 잘못된 것이라 구독은 남긴다. */
    @Test
    fun `a refused push ends without a retry and keeps the subscription`() {
        server.answer = { it.answer(403, """{"reason":"BadJwtToken"}""") }
        assertTrue(store.dispatch())
        assertEquals(DeliveryStatus.FAILED to "HTTP_403_BadJwtToken", store.status to store.lastError)
        assertTrue(store.subscribed)
        store.now = store.now.plus(Duration.ofHours(1))
        assertFalse(store.dispatch())
    }

    @Test
    fun `an unavailable service is tried four times`() {
        server.answer = { it.answer(503) }
        for (wait in listOf(Duration.ofSeconds(30), Duration.ofMinutes(10), Duration.ofHours(1))) {
            assertTrue(store.dispatch())
            assertEquals(DeliveryStatus.PENDING to "HTTP_503", store.status to store.lastError)
            assertEquals(store.now.plus(wait), store.availableAt)
            store.now = store.availableAt.minusMillis(1)
            assertFalse(store.dispatch(), "기다리는 동안은 보내지 않는다")
            store.now = store.availableAt
        }
        assertTrue(store.dispatch())
        assertEquals(DeliveryStatus.FAILED to "HTTP_503", store.status to store.lastError)
        assertEquals(4, server.received.size)
    }

    @ParameterizedTest
    @CsvSource("5, PT30S", "600, PT10M", "86400, PT1H")
    fun `retry-after lengthens the wait up to an hour`(seconds: String, wait: Duration) {
        server.answer = { it.answer(429, headers = arrayOf("Retry-After" to seconds)) }
        assertTrue(store.dispatch())
        assertEquals(store.now.plus(wait), store.availableAt)
    }

    /** 받았는지 모르는 푸시는 같은 Topic 과 tag 로 다시 보내, 두 번 도착해도 기기에서 겹친다. */
    @Test
    fun `an unanswered push is repeated with the same topic and tag`() {
        val release = CountDownLatch(1)
        server.answer = { release.await() }
        assertTrue(store.dispatch(requestTimeout = Duration.ofMillis(300)))
        assertEquals(DeliveryStatus.PENDING to "NO_RESPONSE", store.status to store.lastError)
        release.countDown()

        server.answer = { it.answer(201) }
        store.now = store.availableAt
        assertTrue(store.dispatch())
        assertEquals(DeliveryStatus.SENT to null, store.status to store.lastError)
        assertEquals(2, server.received.size)
        assertEquals(1, server.received.map { it.header("Topic") }.toSet().size)
        assertEquals(1, server.received.map { it.message(device) }.toSet().size)
    }

    @Test
    fun `quiet hours hold the push back without using up a try`() {
        // 00:00Z 는 서울의 09:00 다
        val store = quiet(QuietHours(8 * 60, 10 * 60, "Asia/Seoul"))
        assertTrue(store.dispatch())
        assertEquals(Instant.parse("2026-12-27T01:00:00Z"), store.availableAt)
        assertEquals(DeliveryStatus.PENDING to 0, store.status to store.attempt)
        assertEquals(0, server.received.size)

        store.now = store.availableAt
        assertTrue(store.dispatch())
        assertEquals(DeliveryStatus.SENT, store.status)
        assertEquals("82800", server.received.single().header("TTL"), "미룬 만큼 줄어든다")
    }

    /** 저장한 뒤 JVM 의 시간대 목록에서 사라졌다. */
    @Test
    fun `unknown time zone does not stop the push`() {
        val store = quiet(QuietHours(0, 1439, "Mars/Olympus"))
        assertTrue(store.dispatch())
        assertEquals(DeliveryStatus.SENT, store.status)
    }

    @Test
    fun `an expired push is not sent`() {
        store.now = store.expiresAt
        assertTrue(store.dispatch())
        assertEquals(DeliveryStatus.EXPIRED to "TTL_PASSED", store.status to store.lastError)
        assertEquals(0, server.received.size)
    }

    /** 보내는 사이 claim 이 만료돼 다른 프로세스가 다시 잡았다. 결과는 그쪽이 적는다. */
    @ParameterizedTest
    @ValueSource(strings = ["2xx", "HTTP_403", "HTTP_503"])
    fun `a result that comes after the claim was lost is only reported`(result: String, output: CapturedOutput) {
        val gateway = PushGateway { _, _, _ ->
            store.now = store.now.plus(CLAIM_TTL).plusSeconds(1)
            checkNotNull(store.claimNext(UUID.randomUUID(), CLAIM_TTL))
            when (result) {
                "2xx" -> PushOutcome.Delivered
                "HTTP_403" -> PushOutcome.Rejected(result)
                else -> PushOutcome.Retry(result, after = null)
            }
        }
        assertTrue(PushDispatcher(store, gateway, signer.keyId, CLAIM_TTL).dispatchNext())
        assertEquals(DeliveryStatus.PENDING to null, store.status to store.lastError)
        val warnings = output.all.lines().filter { "${store.subscriptionId}" in it }
        assertEquals(1, warnings.size, "$warnings")
        assertTrue(" WARN " in warnings.single() && "적지 못했습니다" in warnings.single(), "$warnings")
        assertTrue("notification=${store.notificationId}" in warnings.single(), "$warnings")
    }

    private fun quiet(hours: QuietHours) =
        MemoryPushStore(device.target(server.endpoint()), signer.keyId, NotificationKind.PUBLISHED, hours)

    private fun MemoryPushStore.dispatch(requestTimeout: Duration = Duration.ofSeconds(10)): Boolean =
        PushDispatcher(this, WebPushGateway(signer, requestTimeout, server::owns), signer.keyId, CLAIM_TTL).dispatchNext()
}
