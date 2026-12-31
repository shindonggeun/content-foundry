package foundry.domainlayer.publishing.domain.model

import java.util.UUID

/** 사실처럼 보이는 AI 생성·수정 장면을 기준으로 기록한다. */
enum class SceneAiUse { SYNTHETIC, NOT_SYNTHETIC, UNKNOWN }

data class SceneAiRecord(val sceneId: UUID, val use: SceneAiUse, val evidenceId: UUID?) {
    val needsReview: Boolean get() = evidenceId == null || use == SceneAiUse.UNKNOWN
}

enum class DisclosureAdvice { SUGGEST_DISCLOSURE, REVIEW_REQUIRED, NO_DISCLOSURE_SUGGESTED }

/** 게시 후보의 검토 자료다. 최종 표시 선택이나 공개 승인을 대신하지 않는다. */
class AiDisclosureSuggestion(records: List<SceneAiRecord>) {
    val reasons = records.toList()
    val needsReview = reasons.isEmpty() || reasons.any { it.needsReview }
    val advice = when {
        reasons.any { it.use == SceneAiUse.SYNTHETIC && !it.needsReview } -> DisclosureAdvice.SUGGEST_DISCLOSURE
        needsReview -> DisclosureAdvice.REVIEW_REQUIRED
        else -> DisclosureAdvice.NO_DISCLOSURE_SUGGESTED
    }
}
