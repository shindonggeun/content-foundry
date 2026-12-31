package foundry.domainlayer.discovery.application.service

import foundry.domainlayer.discovery.domain.model.ClaimContent
import foundry.domainlayer.discovery.domain.model.ClaimType
import foundry.domainlayer.discovery.domain.model.DraftClaim
import foundry.domainlayer.discovery.domain.model.DraftEvidence
import foundry.domainlayer.discovery.domain.model.DraftProblem
import foundry.domainlayer.discovery.domain.model.EvidenceRelation
import foundry.domainlayer.discovery.domain.model.ResearchDraft
import foundry.domainlayer.discovery.domain.model.claimCountProblem
import foundry.domainlayer.discovery.domain.model.evidenceCountProblem
import foundry.domainlayer.discovery.domain.model.problems
import foundry.global.validation.DraftReading
import foundry.global.validation.ShapeProblems
import foundry.global.validation.readingWith
import foundry.global.validation.requiredArrayProblem
import foundry.global.validation.requiredTextProblem
import tools.jackson.databind.JsonNode

/** 근거는 10,000개까지 적을 수 있다. 앞에서부터 이만큼만 답해 응답이 읽은 글보다 커지지 않게 한다. */
internal const val MAX_RESEARCH_PROBLEMS = 100

private val DRAFT_FIELDS: Map<String, (JsonNode?) -> String?> = mapOf("claims" to ::claimsProblem)
private val CLAIM_FIELDS: Map<String, (JsonNode?) -> String?> = mapOf(
    "statement" to ::requiredTextProblem,
    "scope" to ::requiredTextProblem,
    "type" to { it.nameProblem(ClaimType.entries) },
    "evidence" to ::evidenceProblem,
)
private val EVIDENCE_FIELDS: Map<String, (JsonNode?) -> String?> = mapOf(
    "url" to ::requiredTextProblem,
    "quote" to ::requiredTextProblem,
    "relation" to { it.nameProblem(EvidenceRelation.entries) },
)

/**
 * `contracts/research-draft.schema.json` 의 객체를 읽는다. [json] 은 중복 키를 거절하며 읽은 객체여야 한다.
 * 모양이 맞아야 글자와 길이를 본다.
 */
fun readResearchDraft(json: JsonNode): DraftReading<ResearchDraft> {
    val shaped = readResearchShape(json)
    val draft = shaped.value ?: return shaped
    return draft.readingWith(draft.problems().byPath().first(MAX_RESEARCH_PROBLEMS))
}

/**
 * [readResearchDraft] 처럼 읽되 필드의 모양과 개수만 본다. 글자와 길이는 [problems] 로 본다. 모르는 필드는 거절하므로 모델이
 * 스스로 확인했다고 적은 답변은 읽지 않는다.
 */
fun readResearchShape(json: JsonNode): DraftReading<ResearchDraft> {
    val shape = ShapeProblems().apply {
        check(json, DRAFT_FIELDS, at = "")
        if (claimsProblem(json["claims"]) != null) return@apply
        checkEach(json["claims"], CLAIM_FIELDS, at = "/claims")
        json["claims"].values().forEachIndexed { index, claim ->
            val evidence = claim["evidence"]
            if (evidenceProblem(evidence) == null) checkEach(evidence, EVIDENCE_FIELDS, at = "/claims/$index/evidence")
        }
    }
    if (shape.found.isNotEmpty()) return DraftReading(null, shape.found.first(MAX_RESEARCH_PROBLEMS))
    return DraftReading(ResearchDraft(json["claims"].values().map { it.toClaim() }), emptyMap())
}

private fun claimsProblem(claims: JsonNode?): String? = requiredArrayProblem(claims, ::claimCountProblem)

private fun evidenceProblem(evidence: JsonNode?): String? = requiredArrayProblem(evidence, ::evidenceCountProblem)

private fun JsonNode?.nameProblem(names: List<Enum<*>>): String? = requiredTextProblem(this)
    ?: "${names.joinToString { it.name }} 중 하나여야 합니다".takeIf { names.none { it.name == this?.stringValue() } }

/** 오류 본문에 쓸 이름과 이유. */
internal fun List<DraftProblem>.byPath(): Map<String, String> = associate { it.path to it.reason }

internal fun Map<String, String>.first(limit: Int): Map<String, String> =
    if (size <= limit) this else entries.take(limit).associate { it.toPair() }

private fun JsonNode.toClaim() = DraftClaim(
    ClaimContent(this["statement"].stringValue(), this["scope"].stringValue(), ClaimType.valueOf(this["type"].stringValue())),
    this["evidence"].values().map {
        DraftEvidence(
            it["url"].stringValue(), it["quote"].stringValue(), EvidenceRelation.valueOf(it["relation"].stringValue()),
        )
    },
)
