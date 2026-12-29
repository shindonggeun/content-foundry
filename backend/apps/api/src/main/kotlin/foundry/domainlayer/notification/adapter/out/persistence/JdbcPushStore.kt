package foundry.domainlayer.notification.adapter.out.persistence

import foundry.domainlayer.notification.application.port.out.ClaimedDelivery
import foundry.domainlayer.notification.application.port.out.NewSubscription
import foundry.domainlayer.notification.application.port.out.PushStore
import foundry.domainlayer.notification.application.port.out.PushTarget
import foundry.domainlayer.notification.application.port.out.SubscriptionOwner
import foundry.domainlayer.notification.application.port.out.SubscriptionView
import foundry.domainlayer.notification.domain.model.DeliveryStatus
import foundry.global.persistence.instant
import foundry.global.persistence.uuid
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.jvm.optionals.getOrNull

/** status 는 파라미터로 바꾸지 않는다. 부분 인덱스(`push_deliveries_due_idx`)를 타지 못한다. */
internal const val CLAIM_DELIVERY_SQL = """
    WITH due AS (
        SELECT notification_id, subscription_id FROM push_deliveries
        WHERE status = 'PENDING' AND available_at <= CURRENT_TIMESTAMP
          AND (claim_until IS NULL OR claim_until < CURRENT_TIMESTAMP)
        ORDER BY available_at, created_at LIMIT 1 FOR UPDATE SKIP LOCKED
    )
    UPDATE push_deliveries d
    SET claim_token = :token, claim_until = CURRENT_TIMESTAMP + :ttlSeconds * INTERVAL '1 second', attempt = d.attempt + 1
    FROM due
    JOIN notifications n ON n.id = due.notification_id
    JOIN push_subscriptions s ON s.id = due.subscription_id
    JOIN users u ON u.id = s.user_id
    LEFT JOIN notification_quiet_hours q ON q.user_id = s.user_id
    WHERE d.notification_id = due.notification_id AND d.subscription_id = due.subscription_id
    RETURNING d.notification_id, d.subscription_id, d.attempt, d.expires_at, CURRENT_TIMESTAMP AS now,
        n.kind, s.endpoint, s.p256dh, s.auth, s.vapid_key_id, u.enabled AS user_enabled,
        $NOTIFICATION_PERMITTED AS permitted,
        EXISTS (SELECT 1 FROM notification_mutes k WHERE k.user_id = s.user_id AND k.kind = n.kind) AS muted,
        q.start_minute, q.end_minute, q.zone_id
"""

/** `push_subscriptions`, `push_deliveries` */
@Repository
class JdbcPushStore(private val jdbc: JdbcClient) : PushStore {
    override fun lockUser(userId: UUID) {
        jdbc.sql("SELECT id FROM users WHERE id = :userId FOR NO KEY UPDATE").param("userId", userId)
            .query { rs, _ -> rs.uuid("id") }.single()
    }

    override fun findByEndpointForUpdate(endpointHash: String): SubscriptionOwner? = jdbc
        .sql("SELECT id, user_id FROM push_subscriptions WHERE endpoint_hash = :hash FOR UPDATE")
        .param("hash", endpointHash)
        .query { rs, _ -> SubscriptionOwner(rs.uuid("id"), rs.uuid("user_id")) }
        .optional().getOrNull()

    override fun countByUser(userId: UUID): Int =
        jdbc.sql("SELECT count(*) FROM push_subscriptions WHERE user_id = :userId").param("userId", userId)
            .query(Int::class.java).single()

    override fun insert(id: UUID, userId: UUID, subscription: NewSubscription): Boolean = jdbc
        .sql(
            """
            INSERT INTO push_subscriptions (id, user_id, endpoint, endpoint_hash, p256dh, auth, vapid_key_id, user_agent)
            VALUES (:id, :userId, :endpoint, :hash, :p256dh, :auth, :vapidKeyId, :userAgent)
            ON CONFLICT (endpoint_hash) DO NOTHING
            """,
        )
        .param("id", id)
        .param("userId", userId)
        .param("endpoint", subscription.endpoint)
        .param("hash", subscription.endpointHash)
        .param("p256dh", subscription.p256dh)
        .param("auth", subscription.auth)
        .param("vapidKeyId", subscription.vapidKeyId)
        .param("userAgent", subscription.userAgent)
        .update() == 1

    override fun refresh(id: UUID, subscription: NewSubscription) {
        jdbc.sql(
            """
            UPDATE push_subscriptions
            SET p256dh = :p256dh, auth = :auth, vapid_key_id = :vapidKeyId, user_agent = :userAgent,
                updated_at = CURRENT_TIMESTAMP
            WHERE id = :id
            """,
        )
            .param("id", id)
            .param("p256dh", subscription.p256dh)
            .param("auth", subscription.auth)
            .param("vapidKeyId", subscription.vapidKeyId)
            .param("userAgent", subscription.userAgent)
            .update()
    }

    override fun delete(id: UUID): Boolean =
        jdbc.sql("DELETE FROM push_subscriptions WHERE id = :id").param("id", id).update() == 1

    override fun deleteOwned(userId: UUID, id: UUID): Boolean =
        jdbc.sql("DELETE FROM push_subscriptions WHERE id = :id AND user_id = :userId")
            .param("id", id).param("userId", userId).update() == 1

    override fun listByUser(userId: UUID): List<SubscriptionView> = jdbc
        .sql(
            """
            SELECT id, user_agent, created_at, vapid_key_id FROM push_subscriptions
            WHERE user_id = :userId ORDER BY created_at DESC, id
            """,
        )
        .param("userId", userId)
        .query { rs, _ ->
            SubscriptionView(
                id = rs.uuid("id"),
                userAgent = rs.getString("user_agent"),
                createdAt = rs.instant("created_at"),
                vapidKeyId = rs.getString("vapid_key_id"),
            )
        }
        .list()

    /** 잠그지 않으면 그 사이 지워진 구독 하나가 FK 에 걸려 알림까지 되돌린다. */
    override fun fanOut(notificationId: UUID, ttl: Duration) {
        jdbc.sql(
            """
            INSERT INTO push_deliveries (notification_id, subscription_id, expires_at)
            SELECT n.id, s.id, LEAST(n.occurred_at, CURRENT_TIMESTAMP) + :ttlSeconds * INTERVAL '1 second'
            FROM notifications n CROSS JOIN users u JOIN push_subscriptions s ON s.user_id = u.id
            WHERE n.id = :id AND u.enabled AND $NOTIFICATION_PERMITTED
            FOR KEY SHARE OF s
            ON CONFLICT (notification_id, subscription_id) DO NOTHING
            """,
        )
            .param("id", notificationId)
            .param("ttlSeconds", ttl.toSeconds())
            .update()
    }

    override fun claimNext(token: UUID, ttl: Duration): ClaimedDelivery? = jdbc
        .sql(CLAIM_DELIVERY_SQL)
        .param("token", token)
        .param("ttlSeconds", ttl.toSeconds())
        .query { rs, _ ->
            ClaimedDelivery(
                notificationId = rs.uuid("notification_id"),
                subscriptionId = rs.uuid("subscription_id"),
                token = token,
                attempt = rs.getInt("attempt"),
                now = rs.instant("now"),
                expiresAt = rs.instant("expires_at"),
                kind = kindOrNull(rs.getString("kind")),
                target = PushTarget(rs.getString("endpoint"), rs.getString("p256dh"), rs.getString("auth")),
                vapidKeyId = rs.getString("vapid_key_id"),
                userEnabled = rs.getBoolean("user_enabled"),
                permitted = rs.getBoolean("permitted"),
                muted = rs.getBoolean("muted"),
                quietHours = rs.quietHoursOrNull(),
            )
        }
        .optional().getOrNull()

    override fun markSent(claim: ClaimedDelivery): Boolean =
        update(claim, "status = 'SENT', last_error = NULL, finished_at = CURRENT_TIMESTAMP")

    override fun finish(claim: ClaimedDelivery, status: DeliveryStatus, error: String): Boolean = update(
        claim, "status = :status, last_error = :error, finished_at = CURRENT_TIMESTAMP",
        "status" to status.name, "error" to error,
    )

    override fun retryLater(claim: ClaimedDelivery, delay: Duration, error: String): Boolean = update(
        claim, "available_at = CURRENT_TIMESTAMP + :delaySeconds * INTERVAL '1 second', last_error = :error",
        "delaySeconds" to delay.toSeconds(), "error" to error,
    )

    override fun deferUntil(claim: ClaimedDelivery, until: Instant): Boolean = update(
        claim, "available_at = :until, attempt = attempt - 1", "until" to until.atOffset(ZoneOffset.UTC),
    )

    /** claim 을 놓으면서 결과를 적는다. 만료됐어도 다시 잡히지 않았으면 적는다. 보낸 것은 사실이다. */
    private fun update(claim: ClaimedDelivery, change: String, vararg params: Pair<String, Any>): Boolean = jdbc
        .sql(
            """
            UPDATE push_deliveries SET $change, claim_token = NULL, claim_until = NULL
            WHERE notification_id = :notificationId AND subscription_id = :subscriptionId
              AND status = 'PENDING' AND claim_token = :token
            """,
        )
        .params(params.toMap())
        .param("notificationId", claim.notificationId)
        .param("subscriptionId", claim.subscriptionId)
        .param("token", claim.token)
        .update() == 1
}
