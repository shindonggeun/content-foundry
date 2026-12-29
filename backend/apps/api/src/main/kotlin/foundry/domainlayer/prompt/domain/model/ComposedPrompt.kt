package foundry.domainlayer.prompt.domain.model

import foundry.global.hash.stableHash
import java.util.UUID

/** 보내는 사람이 고른 버전과 채운 값. [textHash] 는 미리 본 글의 것이고, 없으면 비교하지 않는다. */
class PromptInput(
    val templateId: UUID,
    val version: Int,
    val variables: Map<String, String>,
    val textHash: String?,
)

/** 변수를 모두 채운 글. */
class ComposedPrompt(val template: PromptTemplate, val text: String) {
    /** 채운 글의 해시. 규칙을 바꾸면 접두어를 올린다. */
    val textHash: String = stableHash("prompt-v1", text)
}
