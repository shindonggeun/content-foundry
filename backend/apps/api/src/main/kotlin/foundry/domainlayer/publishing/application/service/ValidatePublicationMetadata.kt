package foundry.domainlayer.publishing.application.service

import foundry.domainlayer.discovery.application.port.out.ClaimPackReader
import foundry.domainlayer.discovery.application.port.out.EvidenceReviewReader
import foundry.domainlayer.discovery.domain.model.EvidenceFinding
import foundry.domainlayer.discovery.domain.model.EvidenceKey
import foundry.domainlayer.discovery.domain.model.VerificationStatus
import foundry.domainlayer.discovery.domain.model.verify
import foundry.domainlayer.publishing.application.port.out.RecentTitleReader
import foundry.domainlayer.publishing.application.port.out.ScriptFactsReader
import foundry.domainlayer.publishing.domain.model.LinkedText
import foundry.domainlayer.publishing.domain.model.MetadataError
import foundry.domainlayer.publishing.domain.model.MetadataProblem
import foundry.domainlayer.publishing.domain.model.MetadataValidation
import foundry.domainlayer.publishing.domain.model.PublicationMetadata
import foundry.domainlayer.publishing.domain.model.ScriptScope
import foundry.domainlayer.publishing.domain.model.descriptionFits
import foundry.domainlayer.publishing.domain.model.formatErrors
import foundry.domainlayer.publishing.domain.model.similarTitles
import java.time.Instant
import java.util.UUID

/** 한 조사 회차와 대본에 고정한 입력을 검증한다. 외부 요청이나 상태 변경은 없다. */
class ValidatePublicationMetadata(
    private val packs: ClaimPackReader,
    private val reviews: EvidenceReviewReader,
    private val scripts: ScriptFactsReader,
    private val history: RecentTitleReader,
) {
    fun validate(scope: ScriptScope, input: PublicationMetadata, now: Instant): MetadataValidation {
        val errors = input.formatErrors().toMutableSet()
        if (errors.isNotEmpty()) return MetadataValidation(errors)

        val revision = scope.research
        val script = scripts.find(scope)?.takeIf { it.scope == scope }
            ?: return MetadataValidation(setOf(MetadataProblem("/script", MetadataError.SCRIPT_MISMATCH)))
        input.hashtags.forEachIndexed { index, tag ->
            if (tag !in script.reviewedHashtags) errors.add(MetadataProblem("/hashtags/$index", MetadataError.SCRIPT_MISMATCH))
        }
        if (errors.isNotEmpty()) return MetadataValidation(errors)
        val pack = packs.find(revision)?.takeIf { it.revision == revision }
            ?: return MetadataValidation(setOf(MetadataProblem("/claims", MetadataError.MISSING_EVIDENCE)))

        // 후보가 일부 근거만 제출해 반박을 숨길 수 없도록 전체 묶음을 #48과 같은 규칙으로 다시 검사한다.
        val keys = buildSet {
            for (claim in pack.claims) {
                claim.evidence.forEach { add(EvidenceKey(claim.subject, it.sourceVersionId, it.locator)) }
            }
        }
        val records = if (keys.isEmpty()) emptyList() else reviews.find(revision, keys).filter { it.revision == revision }
        val verdicts = pack.verify(records, now).claims.associateBy { it.claimId }
        val findings = records.associate { it.key to it.finding }
        val claims = pack.claims.associateBy { it.subject.claimId }
        val cited = mutableSetOf<UUID>()

        fun checkLine(path: String, line: LinkedText) {
            val subject = claims[line.claimId]?.subject
            when {
                subject == null || subject.version != line.version || subject.statement != line.text ||
                    subject !in script.subjects -> errors.add(MetadataProblem(path, MetadataError.SCRIPT_MISMATCH))
                verdicts[line.claimId]?.status != VerificationStatus.SUPPORTED ->
                    errors.add(MetadataProblem(path, MetadataError.UNVERIFIED_CLAIM))
                else -> cited.add(line.claimId)
            }
        }
        input.titles.forEachIndexed { i, line -> checkLine("/titles/$i", line) }
        input.description.forEachIndexed { i, line -> checkLine("/description/$i", line) }
        if (errors.isNotEmpty()) return MetadataValidation(errors)

        // SUPPORTED 판정은 주장이 인용한 주소와 저장 원문의 일치까지 확인한다.
        val sources = mutableMapOf<UUID, String>()
        for (id in cited) {
            val claim = claims.getValue(id)
            for (item in claim.evidence) {
                val finding = findings[EvidenceKey(claim.subject, item.sourceVersionId, item.locator)]
                if (finding != EvidenceFinding.DIRECT && finding != EvidenceFinding.AUTHORITATIVE) continue
                val url = item.url
                when {
                    url == null -> errors.add(MetadataProblem("/sourceVersionIds", MetadataError.SOURCE_URL_REQUIRED))
                    '?' in url -> errors.add(MetadataProblem("/sourceVersionIds", MetadataError.UNSAFE_SOURCE_URL))
                    else -> sources[item.sourceVersionId] = url
                }
            }
        }
        if (sources.keys != input.sourceVersionIds.toSet()) {
            errors.add(MetadataProblem("/sourceVersionIds", MetadataError.SOURCE_MISMATCH))
        } else if (!input.descriptionFits(input.sourceVersionIds.map(sources::getValue).distinct())) {
            errors.add(MetadataProblem("/description", MetadataError.DESCRIPTION_TOO_LONG))
        }
        if (errors.isNotEmpty()) return MetadataValidation(errors)

        val recent = history.find(revision.channelId).filter { it.channelId == revision.channelId }
        return MetadataValidation(emptySet(), input.similarTitles(recent))
    }
}
