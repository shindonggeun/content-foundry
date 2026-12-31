package foundry.domainlayer.discovery.domain.model

import foundry.domainlayer.search.domain.model.WebUrl
import foundry.global.validation.MULTI_LINE_TEXT
import foundry.global.validation.ONE_LINE_TEXT
import foundry.global.validation.textProblem
import foundry.global.validation.withoutHiddenText
import java.text.Normalizer

private val CLAIMS = 1..200
private val EVIDENCE = 0..50
private val QUOTE = 10..1000
private val CLAIM_TEXT = ONE_LINE_TEXT.withoutHiddenText()

/** 저장된 원문에서 옮긴 글이라 줄바꿈이 있을 수 있다. */
private val QUOTE_TEXT = MULTI_LINE_TEXT.withoutHiddenText()
private val SPACES = Regex("""(?U)\s+""")

/** 답변에서 읽은 주장 묶음. 확인하지 않은 글이라 검증 상태, 검토 결과, 회차와 ID 는 받지 않는다. */
class ResearchDraft(val claims: List<DraftClaim>)

/** 지지하는 근거가 하나도 없는 사실 주장이 있다. */
fun ResearchDraft.hasUnsupportedFact(): Boolean = claims.any { claim ->
    claim.content.type == ClaimType.FACT && claim.evidence.none { it.relation == EvidenceRelation.SUPPORTS }
}

class DraftClaim(val content: ClaimContent, val evidence: List<DraftEvidence>)

/** 문장, 범위, 유형이 모두 같아야 같은 주장이다. */
data class ClaimContent(val statement: String, val scope: String, val type: ClaimType) {
    override fun toString() = "ClaimContent(type=$type)"
}

/** [address] 는 답변이 적은 [url] 을 읽기 기록과 견주게 정규화한 주소다. 서버가 읽을 수 없는 모양이면 null. */
class DraftEvidence(url: String, val quote: String, val relation: EvidenceRelation) {
    val address: WebUrl? = WebUrl.parse(url)
}

/** 인용과 원문을 견줄 모양. 공백은 하나로 줄이고 NFC 로 맞춘다. 대소문자와 문장부호는 그대로 둔다. */
fun quotable(text: String): String = Normalizer.normalize(text.replace(SPACES, " ").trim(), Normalizer.Form.NFC)

/** 주장 수가 틀린 이유. 맞으면 null. */
fun claimCountProblem(count: Int): String? =
    if (count in CLAIMS) null else "주장은 ${CLAIMS.first}~${CLAIMS.last}개여야 합니다"

/** 주장 하나의 근거 수가 틀린 이유. 맞으면 null. */
fun evidenceCountProblem(count: Int): String? = if (count in EVIDENCE) null else "근거는 ${EVIDENCE.last}개까지입니다"

/** 저장할 수 없는 이유. 이름은 `claims/0/evidence/1/quote` 처럼 앞의 `/` 를 뺀 JSON Pointer 다. 원문을 읽었는지는 보지 않는다. */
fun ResearchDraft.problems(): Map<String, String> = buildMap {
    claimCountProblem(claims.size)?.let { put("claims", it) }
    val seen = mutableSetOf<ClaimContent>()
    claims.forEachIndexed { index, claim ->
        val at = "claims/$index"
        if (!seen.add(claim.content)) put(at, "앞의 주장과 문장, 범위, 유형이 같습니다")
        textProblem(claim.content.statement, 1..2000, CLAIM_TEXT)?.let { put("$at/statement", it) }
        textProblem(claim.content.scope, 1..1000, CLAIM_TEXT)?.let { put("$at/scope", it) }
        claim.evidenceProblems().forEach { (name, reason) -> put("$at/$name", reason) }
    }
}

private fun DraftClaim.evidenceProblems(): Map<String, String> = buildMap {
    evidenceCountProblem(evidence.size)?.let { put("evidence", it) }
    val seen = mutableSetOf<Pair<WebUrl, String>>()
    evidence.forEachIndexed { index, item ->
        val at = "evidence/$index"
        if (item.address == null) put("$at/url", "서버가 읽을 수 있는 http 나 https 주소여야 합니다")
        textProblem(item.quote, QUOTE, QUOTE_TEXT)?.let {
            put("$at/quote", it)
            return@forEachIndexed
        }
        // 길이를 본 뒤에 맞춘다. NFC 는 결합 문자가 길게 이어진 글에 제곱 시간을 쓴다
        val quote = quotable(item.quote)
        // 공백으로 길이만 채운 인용은 어느 원문에나 있다
        if (quote.codePointCount(0, quote.length) < QUOTE.first) put("$at/quote", "공백을 줄이면 ${QUOTE.first}자가 되지 않습니다")
        // 한 주소는 원문 버전 하나로 정해지므로 주소가 같으면 버전도 같다
        if (item.address != null && !seen.add(item.address to quote)) put(at, "이 주장에 같은 원문의 같은 인용이 이미 있습니다")
    }
}
