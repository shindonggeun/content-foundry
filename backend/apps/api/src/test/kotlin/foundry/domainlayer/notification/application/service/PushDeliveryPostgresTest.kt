package foundry.domainlayer.notification.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.notification.adapter.out.persistence.CLAIM_DELIVERY_SQL
import foundry.domainlayer.notification.adapter.out.push.VapidSigner
import foundry.domainlayer.notification.adapter.out.push.WebPushGateway
import foundry.domainlayer.notification.application.port.out.ClaimedDelivery
import foundry.domainlayer.notification.application.port.out.NotificationStore
import foundry.domainlayer.notification.application.port.out.PushGateway
import foundry.domainlayer.notification.application.port.out.PushOutcome
import foundry.domainlayer.notification.application.port.out.PushStore
import foundry.domainlayer.notification.application.port.out.PushTarget
import foundry.domainlayer.notification.domain.model.DeliveryStatus
import foundry.domainlayer.notification.domain.model.NotificationKind
import foundry.domainlayer.notification.domain.model.NotificationRequest
import foundry.domainlayer.notification.domain.model.QuietHours
import foundry.support.FakePushServer
import foundry.support.PostgresApiTest
import foundry.support.TestPostgres
import foundry.support.TestUser
import foundry.support.TestVapid
import foundry.support.addChannel
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.allowingFutureKind
import foundry.support.answer
import foundry.support.clearNotifications
import foundry.support.concurrently
import foundry.support.contentReady
import foundry.support.count
import foundry.support.notificationId
import foundry.support.reloginRequired
import foundry.support.subscribe
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID

private val CLAIM_TTL = Duration.ofSeconds(60)

/** P3-08, P3-10: 전송 행을 잡고 결과를 적는다. 응답마다의 처리는 [PushDispatcherTest] 가 본다. */
@PostgresApiTest
class PushDeliveryPostgresTest @Autowired constructor(
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val intake: NotificationIntake,
    private val notifications: NotificationStore,
    private val push: PushStore,
    transactions: PlatformTransactionManager,
) {
    private val transaction = TransactionTemplate(transactions)
    private lateinit var channel: UUID
    private lateinit var member: TestUser

    @BeforeEach
    fun createChannel() {
        jdbc.clearNotifications()
        channel = jdbc.addChannel()
        member = jdbc.addUser(passwords).also { jdbc.addMember(channel, it, "VIEWER") }
    }

    @Test
    fun `a claim carries everything the decision needs`() {
        val subscription = push.subscribe(member)
        val notification = notify(contentReady(channel))
        val claim = claim()!!
        assertEquals(listOf(notification, subscription), listOf(claim.notificationId, claim.subscriptionId))
        assertEquals(NotificationKind.FIRST_REVIEW_READY to 1, claim.kind to claim.attempt)
        assertEquals("https://fcm.googleapis.com/fcm/send/$subscription", claim.target.endpoint)
        assertEquals(listOf(true, true, false), listOf(claim.userEnabled, claim.permitted, claim.muted))
        assertNull(claim.quietHours)
        assertEquals("0123456789abcdef", claim.vapidKeyId)
    }

    /** 늦게 도착한 알림을 새 일처럼 보내지 않는다. 보내는 쪽 시계가 앞서도 24시간을 넘기지 않는다. */
    @ParameterizedTest
    @CsvSource("PT0S, PT24H", "PT-23H, PT1H", "PT-25H, PT-1H", "PT1H, PT24H")
    fun `a push expires a day after the event`(occurred: Duration, expected: Duration) {
        push.subscribe(member)
        notify(contentReady(channel, occurredAt = Instant.now().plus(occurred)))
        val left = claim()!!.run { Duration.between(now, expiresAt) }
        assertTrue(left <= expected.plusSeconds(5) && left > expected.minusMinutes(1), "$left")
        assertTrue(left <= Duration.ofHours(24), "$left")
    }

    /** 종류를 더한 버전에서 되돌렸다. */
    @Test
    fun `a kind this version does not know ends without blocking the next push`() {
        push.subscribe(member)
        jdbc.allowingFutureKind("notifications") {
            val (future, known) = List(2) { notify(contentReady(channel)) }
            jdbc.sql("UPDATE notifications SET kind = 'FUTURE_KIND' WHERE id = ?").param(future).update()
            assertTrue(dispatcher { _, _, _ -> PushOutcome.Delivered }.dispatchNext())
            assertEquals("SKIPPED 1 UNKNOWN_KIND", row(future))
            assertTrue(dispatcher { _, _, _ -> PushOutcome.Delivered }.dispatchNext())
            assertEquals("SENT 1 null", row(known))
        }
    }

    /** 실제 저장소, 전송, 게이트웨이를 잇는다. DB 가 http 주소를 받지 않으므로 보낼 때만 가짜 서버로 돌린다. */
    @Test
    fun `stored pushes go out one by one and a broken one does not hold the rest`() = FakePushServer().use { server ->
        val vapid = TestVapid()
        val signer = VapidSigner(vapid.publicKey, vapid.privateKey, vapid.subject)
        val (broken, ended, working) = List(3) { push.subscribe(member, signer.keyId) }
        val notification = notify(contentReady(channel))
        val pushes = "push_deliveries WHERE notification_id = ? AND subscription_id = ? AND status = ?"
        // 만든 순서대로 나가게 한다
        listOf(broken, ended, working).forEachIndexed { index, subscription ->
            jdbc.sql("UPDATE push_deliveries SET available_at = available_at - ? * INTERVAL '1 s' WHERE subscription_id = ?")
                .params(10 - index, subscription).update()
        }
        server.answer = { it.answer(if (it.requestURI.path.endsWith("$ended")) 410 else 201) }
        val gateway = WebPushGateway(signer, Duration.ofSeconds(10), server::owns)
        var failing = true
        val dispatcher = dispatcher(signer.keyId) { target, message, ttl ->
            check(!failing || !target.endpoint.endsWith("$broken")) { "보내다 실패했다" }
            val endpoint = "${server.origin}/${target.endpoint.substringAfterLast('/')}"
            gateway.send(PushTarget(endpoint, target.p256dh, target.auth), message, ttl)
        }

        assertThrows(IllegalStateException::class.java) { dispatcher.dispatchNext() }
        assertEquals(listOf(true, true, false), List(3) { dispatcher.dispatchNext() })
        assertEquals(listOf("/$ended", "/$working"), server.received.map { it.path })
        assertEquals(0, jdbc.count("push_subscriptions WHERE id = ?", ended))
        assertEquals(1, jdbc.count(pushes, notification, working, "SENT"))
        assertEquals(1, jdbc.count(pushes, notification, broken, "PENDING"))
        assertEquals(1, jdbc.count("notifications"))

        // claim 이 만료되면 실패한 것도 다시 나간다
        failing = false
        expireClaims()
        assertTrue(dispatcher.dispatchNext())
        assertEquals(1, jdbc.count(pushes, notification, broken, "SENT"))
    }

    /** 요청을 받은 뒤에 바뀐 권한과 설정도 보내기 직전에 본다. */
    @Test
    fun `a claim sees permission and settings as they are now`() {
        push.subscribe(member)
        notify(contentReady(channel))
        notifications.mute(member.id, NotificationKind.FIRST_REVIEW_READY)
        notifications.saveQuietHours(member.id, QuietHours(1380, 420, "Asia/Seoul"))
        val first = claim()!!
        assertTrue(first.muted)
        assertEquals(listOf<Any>(1380, 420, "Asia/Seoul"), first.quietHours!!.run { listOf(startMinute, endMinute, zoneId) })

        jdbc.sql("DELETE FROM channel_members WHERE user_id = ?").param(member.id).update()
        assertEquals(true to false, reclaim(first).run { userEnabled to permitted })
        jdbc.sql("UPDATE users SET enabled = false WHERE id = ?").param(member.id).update()
        assertEquals(false, reclaim(first).userEnabled)
    }

    @Test
    fun `account notifications need the admin right at the moment of sending`() {
        val admin = jdbc.addUser(passwords, admin = true)
        push.subscribe(admin)
        notify(reloginRequired())
        val claim = claim()!!
        assertTrue(claim.permitted)
        jdbc.sql("UPDATE users SET is_admin = false WHERE id = ?").param(admin.id).update()
        assertEquals(false, reclaim(claim).permitted)
    }

    @Test
    fun `concurrent loops never claim the same push`() {
        repeat(3) { push.subscribe(member) }
        repeat(10) { notify(contentReady(channel)) }
        val claimed = concurrently(4) { generateSequence { claim() }.toList() }.flatten()
            .map { it.notificationId to it.subscriptionId }
        assertEquals(30, claimed.size)
        assertEquals(30, claimed.toSet().size)
    }

    /** 다른 연결이 잠근 행을 기다리지 않는다. */
    @Test
    fun `a locked push is skipped`() {
        push.subscribe(member)
        val locked = notify(contentReady(channel))
        val other = notify(contentReady(channel))
        TestPostgres.connect().use { connection ->
            connection.autoCommit = false
            connection.prepareStatement("SELECT 1 FROM push_deliveries WHERE notification_id = ? FOR UPDATE").apply {
                setObject(1, locked)
                executeQuery()
            }
            assertEquals(other, claim()!!.notificationId)
            assertNull(claim())
            connection.rollback()
        }
        assertEquals(locked, claim()!!.notificationId)
    }

    @Test
    fun `only the current claim writes the result`() {
        push.subscribe(member)
        val notification = notify(contentReady(channel))
        val old = claim()!!
        assertNull(claim(), "잡혀 있는 동안은 다시 잡히지 않는다")
        val current = reclaim(old)
        assertEquals(2, current.attempt, "결과를 적지 못하고 죽어도 시도는 센다")

        assertEquals(false, push.markSent(old))
        assertEquals(false, push.finish(old, DeliveryStatus.FAILED, "HTTP_400"))
        assertEquals(false, push.retryLater(old, Duration.ZERO, "HTTP_503"))
        assertEquals(false, push.deferUntil(old, old.now))
        assertEquals("PENDING 2 null", row(notification))

        // 만료됐어도 다시 잡히지 않았으면 보낸 사실을 적는다
        expireClaims()
        assertEquals(true, push.markSent(current))
        assertEquals("SENT 2 null", row(notification))
        assertEquals(false, push.markSent(current))
        assertEquals(false, push.finish(current, DeliveryStatus.FAILED, "HTTP_400"))
        assertNull(claim())
    }

    @Test
    fun `a delayed push waits and a deferred one keeps its tries`() {
        push.subscribe(member)
        val notification = notify(contentReady(channel))
        assertEquals(true, claim()!!.let { push.retryLater(it, Duration.ofMinutes(2), "HTTP_503") })
        assertEquals("PENDING 1 HTTP_503", row(notification))
        assertNull(claim())
        val wait = jdbc.sql("SELECT EXTRACT(EPOCH FROM available_at - CURRENT_TIMESTAMP) FROM push_deliveries")
            .query(Double::class.java).single()
        assertTrue(wait in 60.0..120.0, "$wait")

        due()
        val deferred = claim()!!
        val until = deferred.now.plus(Duration.ofHours(8))
        assertEquals(true, push.deferUntil(deferred, until))
        assertEquals("PENDING 1 HTTP_503", row(notification))
        val available = jdbc.sql("SELECT available_at FROM push_deliveries").query(OffsetDateTime::class.java).single()
        assertEquals(until, available.toInstant())
    }

    @Test
    fun `finished pushes keep their reason`() {
        push.subscribe(member)
        val reasons = mapOf(
            DeliveryStatus.FAILED to "HTTP_403_BadJwtToken",
            DeliveryStatus.SKIPPED to "KIND_MUTED",
            DeliveryStatus.EXPIRED to "QUIET_HOURS",
        )
        reasons.forEach { (status, reason) ->
            val notification = notify(contentReady(channel))
            assertTrue(push.finish(claim()!!, status, reason))
            assertEquals("$status 1 $reason", row(notification))
        }
        assertNull(claim())
    }

    @Test
    fun `removing a subscription removes its pushes and keeps the notification`() {
        val (gone, kept) = List(2) { push.subscribe(member) }
        notify(contentReady(channel))
        assertEquals(true, push.delete(gone))
        assertEquals(false, push.delete(gone))
        assertEquals(listOf(kept), jdbc.sql("SELECT subscription_id FROM push_deliveries").query(UUID::class.java).list())
        assertEquals(1, jdbc.count("notifications"))
    }

    @Test
    fun `old notifications are removed oldest first with their reads and pushes`() {
        push.subscribe(member)
        val ids = List(4) { notify(contentReady(channel)) }
        ids.forEach {
            jdbc.sql("INSERT INTO notification_reads (notification_id, user_id) VALUES (?, ?)")
                .params(it, member.id).update()
        }
        // 차례로 200, 100, 91, 89일 전
        ids.zip(listOf(200, 100, 91, 89)).forEach { (id, days) ->
            jdbc.sql("UPDATE notifications SET created_at = CURRENT_TIMESTAMP - ? * INTERVAL '1 day' WHERE id = ?")
                .params(days, id).update()
        }
        assertEquals(2, notifications.purgeOlderThan(Duration.ofDays(90), 2))
        assertEquals(ids.drop(2).toSet(), jdbc.sql("SELECT id FROM notifications").query(UUID::class.java).set())
        repeat(2) { NotificationRetention(notifications).purge() }
        assertEquals(listOf(ids.last()), jdbc.sql("SELECT id FROM notifications").query(UUID::class.java).list())
        listOf("notification_reads", "push_deliveries").forEach {
            assertEquals(listOf(ids.last()), jdbc.sql("SELECT notification_id FROM $it").query(UUID::class.java).list(), it)
        }
    }

    /** 끝난 행이 쌓여도 PENDING 만 순서대로 읽는다. */
    @Test
    fun `claiming uses the partial index`() {
        push.subscribe(member)
        notify(contentReady(channel))
        jdbc.sql(
            """
            WITH old AS (
                INSERT INTO notifications (id, event_id, channel_id, kind, subject_type, subject_id, occurred_at)
                SELECT gen_random_uuid(), gen_random_uuid(), channel_id, kind, subject_type, subject_id, occurred_at
                FROM notifications, generate_series(1, 5000) RETURNING id
            )
            INSERT INTO push_deliveries (notification_id, subscription_id, status, expires_at, finished_at)
            SELECT old.id, s.id, 'SENT', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP FROM old, push_subscriptions s
            """,
        ).update()
        jdbc.sql("ANALYZE push_deliveries").update()
        val plan = jdbc.sql("EXPLAIN $CLAIM_DELIVERY_SQL").param("token", UUID.randomUUID()).param("ttlSeconds", 60)
            .query(String::class.java).list().joinToString("\n")
        assertTrue("Index Scan using push_deliveries_due_idx" in plan, plan)
        assertTrue("Sort" !in plan, plan)
    }

    private fun notify(request: NotificationRequest): UUID {
        transaction.execute { assertTrue(intake.accept(request)) }
        return jdbc.notificationId(request.eventId)
    }

    private fun dispatcher(keyId: String = "0123456789abcdef", gateway: PushGateway) =
        PushDispatcher(push, gateway, keyId, CLAIM_TTL)

    private fun claim(): ClaimedDelivery? = push.claimNext(UUID.randomUUID(), CLAIM_TTL)

    /** [claim] 이 만료된 뒤 다른 프로세스가 다시 잡은 것. */
    private fun reclaim(claim: ClaimedDelivery): ClaimedDelivery {
        expireClaims()
        return claim()!!.also { assertEquals(claim.notificationId, it.notificationId) }
    }

    /** 기다리지 않고 만료를 만든다. */
    private fun expireClaims() {
        jdbc.sql(
            """
            UPDATE push_deliveries SET claim_until = CURRENT_TIMESTAMP - INTERVAL '1 second' WHERE claim_token IS NOT NULL
            """,
        ).update()
    }

    private fun due() {
        jdbc.sql("UPDATE push_deliveries SET available_at = CURRENT_TIMESTAMP").update()
    }

    private fun row(notification: UUID): String = jdbc
        .sql("SELECT status || ' ' || attempt || ' ' || COALESCE(last_error, 'null') FROM push_deliveries WHERE notification_id = ?")
        .param(notification).query(String::class.java).single()
}
