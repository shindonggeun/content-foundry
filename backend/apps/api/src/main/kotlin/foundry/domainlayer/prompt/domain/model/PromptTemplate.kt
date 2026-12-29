package foundry.domainlayer.prompt.domain.model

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
