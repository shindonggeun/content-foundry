package foundry.domainlayer.publishing.domain.model

import foundry.domainlayer.discovery.domain.model.ClaimSubject
import foundry.domainlayer.discovery.domain.model.ResearchRevision
import java.util.UUID

/** 인증한 채널과 대본에서 얻은 범위. 후보가 채널이나 조사 회차를 직접 고르지 않는다. */
data class ScriptScope(val research: ResearchRevision, val revisionId: UUID)

data class ScriptFacts(
    val scope: ScriptScope,
    val subjects: Set<ClaimSubject>,
    val reviewedHashtags: Set<String> = emptySet(),
) {
    override fun toString() = "ScriptFacts(scope=$scope)"
}

/** 첫 단계에서는 한 문구가 검토한 사실 한 문장과 정확히 일치해야 한다. */
data class LinkedText(val text: String, val claimId: UUID, val version: Int) {
    override fun toString() = "LinkedText(claimId=$claimId, version=$version)"
}

data class PublicationMetadata(
    val titles: List<LinkedText>,
    val description: List<LinkedText>,
    val hashtags: List<String>,
    val sourceVersionIds: List<UUID>,
) {
    override fun toString() = "PublicationMetadata(titles=${titles.size}, descriptionLines=${description.size})"
}

data class RecentTitle(val channelId: UUID, val title: String) {
    override fun toString() = "RecentTitle(channelId=$channelId)"
}

enum class MetadataError {
    TITLE_COUNT, TITLE_TOO_LONG, DESCRIPTION_REQUIRED, DESCRIPTION_TOO_LONG, INVALID_TEXT,
    TOO_MANY_HASHTAGS, INVALID_HASHTAG, DUPLICATE, MISSING_EVIDENCE, UNVERIFIED_CLAIM,
    SCRIPT_MISMATCH, SOURCE_MISMATCH, SOURCE_URL_REQUIRED, UNSAFE_SOURCE_URL,
}

data class MetadataProblem(val path: String, val reason: MetadataError)

/** 경고는 같은 채널의 최근 제목과 비슷한 후보의 위치다. 검증 결과는 승인이 아니다. */
class MetadataValidation(val errors: Set<MetadataProblem>, val warnings: Set<String> = emptySet())
