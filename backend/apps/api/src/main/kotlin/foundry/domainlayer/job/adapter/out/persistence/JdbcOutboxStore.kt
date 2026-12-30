package foundry.domainlayer.job.adapter.out.persistence

import foundry.domainlayer.job.application.port.out.ClaimedEvent
import foundry.domainlayer.job.application.port.out.OutboxStore
import foundry.domainlayer.job.domain.model.EventEnvelope
import foundry.global.persistence.instant
import foundry.global.persistence.uuid
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.util.UUID

/** status 는 파라미터로 바꾸지 않는다. 부분 인덱스(`outbox_events_pending_idx`)를 타지 못한다. */
internal const val CLAIM_DUE_SQL = """
    WITH due AS (
        SELECT event_id FROM outbox_events
        WHERE status = 'PENDING' AND available_at <= CURRENT_TIMESTAMP
          AND (relay_lease_until IS NULL OR relay_lease_until < CURRENT_TIMESTAMP)
        ORDER BY available_at, created_at LIMIT :limit FOR UPDATE SKIP LOCKED
    )
    UPDATE outbox_events o
    SET relay_token = :token, relay_lease_until = CURRENT_TIMESTAMP + :ttlSeconds * INTERVAL '1 second'
    FROM due WHERE o.event_id = due.event_id
    RETURNING o.event_id, o.topic_suffix, o.partition_key, o.envelope::text AS envelope, o.created_at,
        o.envelope ->> 'traceId' AS trace_id, o.job_id, o.envelope ->> 'contentId' AS content_id
"""

/** `outbox_events`. 컬럼과 봉투의 값이 다르면 DB 가 거절한다. */
@Repository
class JdbcOutboxStore(private val jdbc: JdbcClient, private val json: JsonMapper) : OutboxStore {
    override fun append(topicSuffix: String, partitionKey: String, envelope: EventEnvelope) {
        jdbc.sql(
            """
            INSERT INTO outbox_events
                (event_id, channel_id, topic_suffix, partition_key, event_type, job_id, dispatch_generation, envelope)
            VALUES (:eventId, :channelId, :topicSuffix, :partitionKey, :eventType, :jobId, :generation,
                CAST(:envelope AS jsonb))
            """,
        )
            .param("eventId", envelope.eventId)
            .param("channelId", envelope.channelId)
            .param("topicSuffix", topicSuffix)
            .param("partitionKey", partitionKey)
            .param("eventType", envelope.eventType)
            .param("jobId", envelope.jobId)
            .param("generation", envelope.dispatchGeneration)
            .param("envelope", json.writeValueAsString(envelope))
            .update()
    }

    /** RETURNING 은 순서를 보장하지 않아 다시 정렬한다. */
    override fun claimDue(token: UUID, limit: Int, ttl: Duration): List<ClaimedEvent> = jdbc
        .sql(CLAIM_DUE_SQL)
        .param("token", token)
        .param("limit", limit)
        .param("ttlSeconds", ttl.toSeconds())
        .query { rs, _ ->
            ClaimedEvent(
                eventId = rs.uuid("event_id"),
                topicSuffix = rs.getString("topic_suffix"),
                partitionKey = rs.getString("partition_key"),
                envelope = rs.getString("envelope"),
                createdAt = rs.instant("created_at"),
                traceId = rs.getString("trace_id"),
                jobId = rs.getObject("job_id", UUID::class.java),
                // 로그용 값의 결함이 발행을 막지 않게 한다
                contentId = rs.getString("content_id")?.let { value ->
                    try {
                        UUID.fromString(value).takeIf { it.toString() == value }
                    } catch (_: IllegalArgumentException) {
                        null
                    }
                },
            )
        }
        .list()
        .sortedBy { it.createdAt }

    override fun markSent(token: UUID, eventIds: Collection<UUID>): Int = jdbc
        .sql(
            """
            UPDATE outbox_events SET status = 'SENT', sent_at = CURRENT_TIMESTAMP
            WHERE status = 'PENDING' AND relay_token = :token AND event_id IN (:eventIds)
            """,
        )
        .param("token", token)
        .param("eventIds", eventIds)
        .update()
}
