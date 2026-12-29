package foundry.domainlayer.notification.adapter.out.push

import foundry.domainlayer.notification.application.port.out.PushTarget
import foundry.domainlayer.notification.application.service.PushDispatcher
import foundry.domainlayer.notification.domain.model.DeliveryStatus
import foundry.support.FakePushServer
import foundry.support.MemoryPushStore
import foundry.support.TestDevice
import foundry.support.TestVapid
import foundry.support.answer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch

/** P3-09: 실패한 전송의 로그와 DB 에 구독 주소, 키, 토큰, 응답 본문이 남지 않는다. */
@ExtendWith(OutputCaptureExtension::class)
class PushLogTest {
    private val server = FakePushServer()
    private val device = TestDevice.random()
    private val vapid = TestVapid()
    private val signer = VapidSigner(vapid.publicKey, vapid.privateKey, vapid.subject)
    private val endpoint = server.endpoint()
    private val errors = mutableListOf<String?>()

    @AfterEach
    fun close() = server.close()

    @Test
    fun `failures leave only the ids and a code`(output: CapturedOutput) {
        val leaking = """{"reason":"$endpoint","endpoint":"$endpoint","auth":"${device.auth}"}"""
        val stores = buildList {
            server.answer = { it.answer(401, leaking) }
            add(fail())
            server.answer = { it.answer(429, leaking) }
            add(fail())
            server.answer = { it.answer(410, leaking) }
            add(fail())
            val release = CountDownLatch(1)
            server.answer = { release.await() }
            add(fail(requestTimeout = Duration.ofMillis(300)))
            release.countDown()
            server.answer = { }
            add(fail())
            add(fail(PushTarget(endpoint, "-".repeat(87), device.auth)))
            server.close()
            add(fail())
        }
        assertEquals(
            listOf("HTTP_401", "HTTP_429", null, "NO_RESPONSE", "NO_RESPONSE", "ENCRYPTION_FAILED", "CONNECT_FAILED"),
            errors,
        )
        stores.map { "notification=${it.notificationId} subscription=${it.subscriptionId}" }
            .forEach { assertTrue(it in output.all, it) }
        assertTrue(output.all.lines().any { " ERROR " in it && "code=HTTP_401" in it }, "서버 인증 거절은 운영자가 고친다")

        val tokens = server.received.mapNotNull { it.header("Authorization") }.flatMap { it.split(' ', ',', '=') }
        val secrets = listOf(
            endpoint, endpoint.substringAfterLast('/'), device.p256dh, device.auth,
            vapid.publicKey, vapid.privateKey, "vapid t=",
        ) + tokens.filter { it.length > 40 }
        assertTrue(tokens.any { it.length > 40 })
        secrets.forEach { assertTrue(it !in output.all, "로그에 ${it.take(12)} 이(가) 남았다") }
    }

    /** 잡은 전송을 그대로 찍어도 주소와 키가 나오지 않는다. */
    @Test
    fun `claims do not print their target`() {
        val target = device.target(endpoint)
        val claim = MemoryPushStore(target, signer.keyId).claimNext(UUID.randomUUID(), Duration.ofSeconds(60))
        listOf("$claim", "$target").forEach { text ->
            listOf(endpoint, device.p256dh, device.auth).forEach { assertTrue(it !in text) }
        }
    }

    private fun fail(
        target: PushTarget = device.target(endpoint),
        requestTimeout: Duration = Duration.ofSeconds(10),
    ) = MemoryPushStore(target, signer.keyId).also { store ->
        val gateway = WebPushGateway(signer, requestTimeout, server::owns)
        assertTrue(PushDispatcher(store, gateway, signer.keyId, Duration.ofSeconds(60)).dispatchNext())
        assertTrue(store.status != DeliveryStatus.SENT)
        errors += store.lastError
    }
}
