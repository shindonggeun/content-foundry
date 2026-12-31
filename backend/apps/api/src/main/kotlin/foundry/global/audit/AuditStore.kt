package foundry.global.audit

import java.util.UUID

/** 로그인과 2단계 인증처럼 채널에 속하지 않는 변경은 [channelId] 가 null 이다. */
class AuditEvent(
    /** 사람이 시키지 않고 시스템이 스스로 한 변경은 null 이다. */
    val actorId: UUID?,
    val channelId: UUID?,
    /** `CONTENT` 와 `CONTENT_REVISION` 의 이름은 채널의 모든 멤버가 제작 기록에서 본다. 판정 이유나 내부 정보를 넣지 않는다. */
    val action: String,
    val entityType: String,
    val entityId: UUID,
    val traceId: String,
    /** 화면에 그대로 보여도 되는 값만 넣는다. */
    val details: Map<String, String> = emptyMap(),
)

/** 감사 기록은 추가만 한다. 기록하는 변경과 같은 트랜잭션에서 부른다. */
interface AuditStore {
    fun record(event: AuditEvent)
}
