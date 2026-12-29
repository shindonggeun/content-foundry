package foundry.domainlayer.notification.adapter.out.persistence

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.notification.application.port.out.NotificationStore
import foundry.domainlayer.notification.domain.model.IntakeIgnore
import foundry.domainlayer.notification.domain.model.NOTIFICATION_ROLE
import foundry.domainlayer.notification.domain.model.NotificationKind
import foundry.domainlayer.notification.domain.model.NotificationPosition
import foundry.domainlayer.notification.domain.model.NotificationRequest
import foundry.domainlayer.notification.domain.model.NotificationView
import foundry.domainlayer.notification.domain.model.QuietHours
import foundry.domainlayer.notification.domain.model.SubjectType
import foundry.global.persistence.instant
import foundry.global.persistence.instantOrNull
import foundry.global.persistence.uuid
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.jvm.optionals.getOrNull

/** 사용자 `u` 가 지금 알림 `n` 을 받고 볼 수 있는지. 목록, 읽음, 전송 행 만들기, 전송 직전 판정이 모두 이 조건을 쓴다. */
internal const val NOTIFICATION_PERMITTED = """
    (CASE WHEN n.channel_id IS NULL THEN u.is_admin
          ELSE EXISTS (SELECT 1 FROM channel_members m WHERE m.channel_id = n.channel_id AND m.user_id = u.id) END)
"""

/** 이 코드가 모르는 종류의 알림은 없는 것으로 다룬다. 종류를 더한 버전에서 되돌렸거나 두 버전이 함께 돌 때 생긴다. */
private const val KIND_KNOWN = "n.kind IN (:kinds)"
private val KINDS = NotificationKind.entries.map { it.name }

/** 뒤에 정렬이나 조건을 더 붙인다. */
private const val SELECT_VISIBLE = """
    SELECT n.id, n.channel_id, n.kind, n.subject_type, n.subject_id, n.occurred_at, n.created_at, r.read_at
    FROM notifications n
    JOIN users u ON u.id = :userId
    LEFT JOIN notification_reads r ON r.notification_id = n.id AND r.user_id = u.id
    WHERE $NOTIFICATION_PERMITTED AND $KIND_KNOWN
"""

/** 모든 알림보다 앞. PostgreSQL 은 UUID 를 부호 없이 비교하므로 모든 비트가 1 인 값이 가장 크다. */
private val START = NotificationPosition(Instant.parse("9999-12-31T23:59:59.999999Z"), UUID(-1, -1))

/** `notifications`, `notification_reads`, `notification_mutes`, `notification_quiet_hours` 와 알림 소비자의 `inbox_events` */
@Repository
class JdbcNotificationStore(private val jdbc: JdbcClient) : NotificationStore {
    override fun channelExists(channelId: UUID): Boolean =
        jdbc.sql("SELECT EXISTS (SELECT 1 FROM channels WHERE id = :id)").param("id", channelId)
            .query(Boolean::class.java).single()

    override fun recordInbox(eventId: UUID, ignored: IntakeIgnore?): Boolean = jdbc
        .sql(
            """
            INSERT INTO inbox_events (consumer_role, event_id, outcome, reason)
            VALUES (:role, :eventId, :outcome, :reason)
            ON CONFLICT (consumer_role, event_id) DO NOTHING
            """,
        )
        .param("role", NOTIFICATION_ROLE)
        .param("eventId", eventId)
        .param("outcome", if (ignored == null) "ACCEPTED" else "IGNORED")
        .param("reason", ignored?.name)
        .update() == 1

    override fun insert(id: UUID, request: NotificationRequest): Boolean = jdbc
        .sql(
            """
            INSERT INTO notifications (id, event_id, channel_id, kind, subject_type, subject_id, occurred_at)
            VALUES (:id, :eventId, :channelId, :kind, :subjectType, :subjectId, :occurredAt)
            ON CONFLICT (event_id) DO NOTHING
            """,
        )
        .param("id", id)
        .param("eventId", request.eventId)
        .param("channelId", request.channelId)
        .param("kind", request.kind.name)
        .param("subjectType", request.subjectType.name)
        .param("subjectId", request.subjectId)
        .param("occurredAt", request.occurredAt.atOffset(ZoneOffset.UTC))
        .update() == 1

    override fun list(viewer: Actor, before: NotificationPosition?, limit: Int): List<NotificationView> = jdbc
        .sql(
            """
            $SELECT_VISIBLE AND (n.created_at, n.id) < (:beforeCreatedAt, :beforeId)
            ORDER BY n.created_at DESC, n.id DESC
            LIMIT :limit
            """,
        )
        .param("userId", viewer.userId)
        .param("kinds", KINDS)
        .param("beforeCreatedAt", (before ?: START).createdAt.atOffset(ZoneOffset.UTC))
        .param("beforeId", (before ?: START).id)
        .param("limit", limit)
        .query { rs, _ -> rs.toView() }
        .list()

    /**
     * 한 문장으로 쓰고 읽으면 동시에 읽은 다른 기기의 행이 보이지 않아 읽은 시각이 비어 나간다.
     * 알림 행을 잠그지 않으면 그 사이 정리된 알림이 404 가 아니라 FK 오류가 된다.
     */
    override fun markRead(viewer: Actor, id: UUID): NotificationView? {
        jdbc.sql(
            """
            INSERT INTO notification_reads (notification_id, user_id)
            SELECT n.id, u.id FROM notifications n JOIN users u ON u.id = :userId
            WHERE $NOTIFICATION_PERMITTED AND $KIND_KNOWN AND n.id = :id
            FOR KEY SHARE OF n
            ON CONFLICT (notification_id, user_id) DO NOTHING
            """,
        ).param("userId", viewer.userId).param("kinds", KINDS).param("id", id).update()
        return jdbc.sql("$SELECT_VISIBLE AND n.id = :id")
            .param("userId", viewer.userId)
            .param("kinds", KINDS)
            .param("id", id)
            .query { rs, _ -> rs.toView() }
            .optional().getOrNull()
    }

    override fun mutedKinds(userId: UUID): Set<NotificationKind> =
        jdbc.sql("SELECT kind FROM notification_mutes WHERE user_id = :userId").param("userId", userId)
            .query(String::class.java).list().mapNotNull(::kindOrNull).toSet()

    override fun mute(userId: UUID, kind: NotificationKind) {
        jdbc.sql(
            """
            INSERT INTO notification_mutes (user_id, kind) VALUES (:userId, :kind)
            ON CONFLICT (user_id, kind) DO NOTHING
            """,
        ).param("userId", userId).param("kind", kind.name).update()
    }

    override fun unmute(userId: UUID, kind: NotificationKind) {
        jdbc.sql("DELETE FROM notification_mutes WHERE user_id = :userId AND kind = :kind")
            .param("userId", userId).param("kind", kind.name).update()
    }

    override fun quietHours(userId: UUID): QuietHours? = jdbc
        .sql("SELECT start_minute, end_minute, zone_id FROM notification_quiet_hours WHERE user_id = :userId")
        .param("userId", userId)
        .query { rs, _ -> rs.quietHoursOrNull() }
        .optional().getOrNull()

    override fun saveQuietHours(userId: UUID, hours: QuietHours) {
        jdbc.sql(
            """
            INSERT INTO notification_quiet_hours (user_id, start_minute, end_minute, zone_id)
            VALUES (:userId, :startMinute, :endMinute, :zoneId)
            ON CONFLICT (user_id) DO UPDATE
            SET start_minute = EXCLUDED.start_minute, end_minute = EXCLUDED.end_minute, zone_id = EXCLUDED.zone_id,
                updated_at = CURRENT_TIMESTAMP
            """,
        )
            .param("userId", userId)
            .param("startMinute", hours.startMinute)
            .param("endMinute", hours.endMinute)
            .param("zoneId", hours.zoneId)
            .update()
    }

    override fun clearQuietHours(userId: UUID) {
        jdbc.sql("DELETE FROM notification_quiet_hours WHERE user_id = :userId").param("userId", userId).update()
    }

    override fun purgeOlderThan(age: Duration, limit: Int): Int = jdbc
        .sql(
            """
            WITH old AS (
                SELECT id FROM notifications WHERE created_at < CURRENT_TIMESTAMP - :ageSeconds * INTERVAL '1 second'
                ORDER BY created_at LIMIT :limit
            )
            DELETE FROM notifications n USING old WHERE n.id = old.id
            """,
        )
        .param("ageSeconds", age.toSeconds())
        .param("limit", limit)
        .update()

    private fun ResultSet.toView() = NotificationView(
        id = uuid("id"),
        channelId = getObject("channel_id", UUID::class.java),
        kind = NotificationKind.valueOf(getString("kind")),
        subjectType = SubjectType.valueOf(getString("subject_type")),
        subjectId = getObject("subject_id", UUID::class.java),
        occurredAt = instant("occurred_at"),
        createdAt = instant("created_at"),
        readAt = instantOrNull("read_at"),
    )
}

/** 이 코드가 모르는 종류면 null. */
internal fun kindOrNull(name: String?): NotificationKind? = NotificationKind.entries.find { it.name == name }

/** 설정하지 않은 사용자는 LEFT JOIN 이 모든 컬럼을 NULL 로 채운다. */
internal fun ResultSet.quietHoursOrNull(): QuietHours? =
    getString("zone_id")?.let { QuietHours(getInt("start_minute"), getInt("end_minute"), it) }
