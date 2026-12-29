package foundry.support

import foundry.domainlayer.notification.application.port.out.NewSubscription
import foundry.domainlayer.notification.application.port.out.PushStore
import foundry.domainlayer.notification.domain.model.NotificationKind
import foundry.domainlayer.notification.domain.model.NotificationRequest
import foundry.domainlayer.notification.domain.model.SubjectType
import org.awaitility.Awaitility.await
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** 전송은 DB 전체의 행을 잡으므로 알림 테스트는 빈 테이블에서 시작한다. */
fun JdbcClient.clearNotifications() {
    sql("TRUNCATE notifications, push_subscriptions, notification_mutes, notification_quiet_hours CASCADE").update()
}

/** 종류를 더한 버전이 적은 행을 이 코드가 읽는다. [block] 안에서만 `FUTURE_KIND` 를 넣을 수 있고, 끝나면 그 행을 지운다. */
fun JdbcClient.allowingFutureKind(table: String, block: () -> Unit) {
    val constraint = "${table}_kind"
    val definition = sql("SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = ?").param(constraint)
        .query(String::class.java).single()
    sql("ALTER TABLE $table DROP CONSTRAINT $constraint").update()
    try {
        block()
    } finally {
        sql("DELETE FROM $table WHERE kind = 'FUTURE_KIND'").update()
        sql("ALTER TABLE $table ADD CONSTRAINT $constraint $definition").update()
    }
}

/** 다른 연결이 [table] 의 행을 지우고 커밋하기 전에 [action] 을 시작한다. [action] 이 그 연결을 기다리면 커밋한다. */
fun <T> whileDeleting(table: String, id: UUID, action: () -> T): T = TestPostgres.connect().use { holder ->
    holder.autoCommit = false
    holder.prepareStatement("DELETE FROM $table WHERE id = ?").use {
        it.setObject(1, id)
        check(it.executeUpdate() == 1)
    }
    val result = CompletableFuture.supplyAsync(action)
    await().atMost(Duration.ofSeconds(9)).until {
        val sql = "SELECT count(*) FROM pg_locks WHERE NOT granted AND pg_backend_pid() = ANY (pg_blocking_pids(pid))"
        holder.createStatement().use { statement -> statement.executeQuery(sql).run { next() && getInt(1) > 0 } }
    }
    holder.commit()
    result.get(20, TimeUnit.SECONDS)
}

fun JdbcClient.addChannel(): UUID = UUID.randomUUID().also {
    sql("INSERT INTO channels (id, slug, locale, zone_id) VALUES (?, ?, 'ko-KR', 'Asia/Seoul')")
        .params(it, randomSlug()).update()
}

fun JdbcClient.notificationId(eventId: UUID): UUID =
    sql("SELECT id FROM notifications WHERE event_id = ?").param(eventId).query(UUID::class.java).single()

fun contentReady(
    channelId: UUID,
    eventId: UUID = UUID.randomUUID(),
    occurredAt: Instant = Instant.now(),
) = NotificationRequest(
    eventId, channelId, NotificationKind.FIRST_REVIEW_READY, SubjectType.CONTENT, UUID.randomUUID(), occurredAt,
)

/** 채널에 속하지 않아 관리자만 받는다. */
fun reloginRequired(eventId: UUID = UUID.randomUUID()) =
    NotificationRequest(eventId, null, NotificationKind.RELOGIN_REQUIRED, SubjectType.NONE, null, Instant.now())

/** 새 기기의 구독 ID. */
fun PushStore.subscribe(user: TestUser, vapidKeyId: String = "0123456789abcdef"): UUID = UUID.randomUUID().also {
    val endpoint = "https://fcm.googleapis.com/fcm/send/$it"
    val subscription = with(TestDevice.random()) { NewSubscription(endpoint, p256dh, auth, vapidKeyId, userAgent = null) }
    check(insert(it, user.id, subscription))
}
