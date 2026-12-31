package foundry.global.persistence

import foundry.global.audit.AuditEvent
import foundry.global.audit.AuditStore
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

/**
 * `audit_log`. 시각은 트랜잭션을 시작한 때가 아니라 적는 때다. 같은 행을 잠그고 적은 기록은 잠근 순서대로 읽힌다. 잠금을 오래
 * 기다린 변경이 먼저 끝난 변경의 앞에 끼지 않는다.
 */
@Repository
class JdbcAuditStore(private val jdbc: JdbcClient, private val json: JsonMapper) : AuditStore {
    override fun record(event: AuditEvent) {
        jdbc.sql(
            """
            INSERT INTO audit_log (id, actor_id, channel_id, action, entity_type, entity_id, trace_id, safe_details, created_at)
            VALUES (:id, :actorId, :channelId, :action, :entityType, :entityId, :traceId, CAST(:details AS jsonb), clock_timestamp())
            """,
        )
            .param("id", UUID.randomUUID())
            .param("actorId", event.actorId)
            .param("channelId", event.channelId)
            .param("action", event.action)
            .param("entityType", event.entityType)
            .param("entityId", event.entityId)
            .param("traceId", event.traceId)
            .param("details", json.writeValueAsString(event.details))
            .update()
    }
}
