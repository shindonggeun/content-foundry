package foundry.application.prompt

import java.time.Instant
import java.util.UUID

/** 저장할 때마다 [version] 이 1 오르고 이전 버전은 바뀌지 않는다. */
class PromptTemplateSummary(
    val id: UUID,
    val name: String,
    val version: Int,
    val archivedAt: Instant?,
    val createdAt: Instant,
    /** 이 버전을 저장한 시각 */
    val updatedAt: Instant,
)

/** 템플릿의 버전 하나. */
class PromptTemplate(val summary: PromptTemplateSummary, val channelId: UUID, val body: String)

/** 메시지가 기록하는 템플릿 버전. */
class TemplateRef(val templateId: UUID, val version: Int)

/** 목록에서의 자리. 최근에 만든 것이 앞이고, 같은 시각은 ID 로 가른다. */
class PromptTemplatePosition(val createdAt: Instant, val id: UUID)

/** 버전은 지우거나 바꾸지 않는다. 버전을 고르지 않는 조회는 가장 큰 버전을 읽는다. */
interface PromptTemplateStore {
    /** 첫 버전과 함께 만든다. */
    fun insert(id: UUID, channelId: UUID, name: String, body: String, createdBy: UUID): PromptTemplate

    /** 템플릿이 없거나 [userId] 가 그 채널의 멤버가 아니면 null. */
    fun findByMember(templateId: UUID, userId: UUID): PromptTemplate?

    /** 이 채널의 템플릿이 아니거나 없는 버전이면 null. */
    fun find(channelId: UUID, templateId: UUID, version: Int): PromptTemplate?

    /** 채널의 템플릿을 [after] 다음부터 [limit] 개까지. [archived] 면 보관한 것만, 아니면 쓰는 것만 읽는다. */
    fun findByChannel(
        channelId: UUID,
        archived: Boolean,
        after: PromptTemplatePosition?,
        limit: Int,
    ): List<PromptTemplateSummary>

    /** 트랜잭션이 끝날 때까지 템플릿을 잠그고 읽는다. 저장과 보관은 모두 이것부터 부른다. */
    fun lock(templateId: UUID): PromptTemplate

    /** [lock] 으로 읽은 [template] 의 다음 버전을 넣는다. */
    fun appendVersion(template: PromptTemplate, name: String, body: String, createdBy: UUID): PromptTemplate

    /** [lock] 으로 잠근 템플릿만 바꾼다. */
    fun setArchived(templateId: UUID, archived: Boolean): PromptTemplate
}
