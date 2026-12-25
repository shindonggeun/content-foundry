package foundry.adapter.persistence

import foundry.application.audit.AuditEvent
import foundry.application.audit.AuditStore
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.util.UUID

/** `audit_log` */
@Repository
class JdbcAuditStore(private val jdbc: JdbcClient) : AuditStore {
    override fun record(event: AuditEvent) {
        jdbc.sql(
            """
            INSERT INTO audit_log (id, actor_id, channel_id, action, entity_type, entity_id, trace_id)
            VALUES (:id, :actorId, :channelId, :action, :entityType, :entityId, :traceId)
            """,
        )
            .param("id", UUID.randomUUID())
            .param("actorId", event.actorId)
            .param("channelId", event.channelId)
            .param("action", event.action)
            .param("entityType", event.entityType)
            .param("entityId", event.entityId)
            .param("traceId", event.traceId)
            .update()
    }
}
