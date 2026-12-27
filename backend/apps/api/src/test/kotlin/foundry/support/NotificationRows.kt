package foundry.support

import foundry.application.notification.NewSubscription
import foundry.application.notification.NotificationKind
import foundry.application.notification.NotificationRequest
import foundry.application.notification.PushStore
import foundry.application.notification.SubjectType
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Instant
import java.util.UUID

/** 전송은 DB 전체의 행을 잡으므로 알림 테스트는 빈 테이블에서 시작한다. */
fun JdbcClient.clearNotifications() {
    sql("TRUNCATE notifications, push_subscriptions, notification_mutes, notification_quiet_hours CASCADE").update()
}

fun JdbcClient.addChannel(): UUID = UUID.randomUUID().also {
    sql("INSERT INTO channels (id, slug, locale, zone_id) VALUES (?, ?, 'ko-KR', 'Asia/Seoul')")
        .params(it, randomSlug()).update()
}

fun JdbcClient.notificationId(eventId: UUID): UUID =
    sql("SELECT id FROM notifications WHERE event_id = ?").param(eventId).query(UUID::class.java).single()

fun contentReady(channelId: UUID, eventId: UUID = UUID.randomUUID()) = NotificationRequest(
    eventId, channelId, NotificationKind.FIRST_REVIEW_READY, SubjectType.CONTENT, UUID.randomUUID(), Instant.now(),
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
