package foundry.application.audit

import java.util.UUID

class AuditEvent(
    val actorId: UUID,
    val channelId: UUID,
    val action: String,
    val entityType: String,
    val entityId: UUID,
    val traceId: String,
)

/** 감사 기록은 추가만 한다. 기록하는 변경과 같은 트랜잭션에서 부른다. */
interface AuditStore {
    fun record(event: AuditEvent)
}
