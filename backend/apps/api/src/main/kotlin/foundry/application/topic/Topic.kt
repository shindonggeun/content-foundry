package foundry.application.topic

import java.time.Instant
import java.util.UUID

/**
 * `contracts/openapi.yaml` 의 `TopicStatus` 와 같다. 지금 쓰는 값은 [TRIAGED] 뿐이고 나머지 전이는 P2 가 정한다.
 * 주제 승인은 상태가 아니라 `approvals` 의 기록이다(ADR-027).
 */
enum class TopicStatus(val allowsContent: Boolean = true) {
    DISCOVERED, TRIAGED, APPROVED_FOR_RESEARCH, RESEARCHING, RESEARCH_READY, VERIFIED_FOR_SCRIPT,
    HOLD(allowsContent = false),
    REJECTED(allowsContent = false),
}

class NewTopic(val title: String, val brief: String?)

class Topic(
    val id: UUID,
    val channelId: UUID,
    val title: String,
    val brief: String?,
    val status: TopicStatus,
    val createdAt: Instant,
)

interface TopicStore {
    fun insert(id: UUID, channelId: UUID, topic: NewTopic, status: TopicStatus): Topic

    /** 주제가 없거나 [userId] 가 그 채널의 멤버가 아니면 null. */
    fun findByMember(topicId: UUID, userId: UUID): Topic?
}
