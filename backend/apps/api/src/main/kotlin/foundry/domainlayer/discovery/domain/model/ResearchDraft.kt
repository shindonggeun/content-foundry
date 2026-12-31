package foundry.domainlayer.discovery.domain.model

import foundry.domainlayer.search.domain.model.WebUrl
import foundry.global.validation.MULTI_LINE_TEXT
import foundry.global.validation.ONE_LINE_TEXT
import foundry.global.validation.textProblem
import foundry.global.validation.withoutHiddenText
import java.text.Normalizer

private val CLAIMS = 1..200
private val STATEMENT = 1..2000
private val SCOPE = 1..1000
private val EVIDENCE = 0..50
private val QUOTE = 10..1000
private val CLAIM_TEXT = ONE_LINE_TEXT.withoutHiddenText()

/** 저장된 원문에서 옮긴 글이라 줄바꿈이 있을 수 있다. */
private val QUOTE_TEXT = MULTI_LINE_TEXT.withoutHiddenText()
private val SPACES = Regex("""(?U)\s+""")

/** 답변에서 읽은 주장 묶음. 확인하지 않은 글이라 검증 상태, 검토 결과, 회차와 ID 는 받지 않는다. */
class ResearchDraft(val claims: List<DraftClaim>) {
    init {
        require(claimCountProblem(claims.size) == null) { "주장이 ${claims.size}개입니다" }
    }
}

/**
 * 답변의 주장을 조사 회차로 저장할 수 없는 이유. 이름이 `research_runs.held_claims` 와 API 의 `reason` 으로 나가므로 뜻을 바꾸지
 * 않고 더하기만 한다. [field] 는 문제가 있는 필드이고, 주장이나 근거 전체의 문제면 null 이다.
 */
enum class DraftProblemCode(val field: String?) {
    CLAIM_DUPLICATED(null),

    /** 다시 쓴 답변에 처음 조사한 답변에 없던 주장이 있다. 유형을 바꾸거나 고쳐 쓴 주장도 그렇다. */
    CLAIM_NOT_RESEARCHED(null),
    STATEMENT_INVALID("statement"),
    SCOPE_INVALID("scope"),

    /** 지지하는 근거가 없는 사실. 사람은 이런 주장도 저장하고 검토할 수 있어 조사 작업만 본다. */
    SUPPORT_MISSING("evidence"),
    EVIDENCE_TOO_MANY("evidence"),
    URL_INVALID("url"),
    SOURCE_NOT_READ("url"),
    QUOTE_INVALID("quote"),
    QUOTE_NOT_FOUND("quote"),
    EVIDENCE_DUPLICATED(null),
}

/** [claim] 과 [evidence] 는 답변 속의 순서이고 0 부터다. [evidence] 가 null 이면 주장의 문제다. [reason] 에 답변의 글은 넣지 않는다. */
class DraftProblem(val code: DraftProblemCode, val claim: Int, val evidence: Int?, val reason: String) {
    /** `claims/0/evidence/1/quote` 처럼 앞의 `/` 를 뺀 JSON Pointer. */
    val path: String
        get() = listOfNotNull("claims/$claim", evidence?.let { "evidence/$it" }, code.field).joinToString("/")
}

class DraftClaim(val content: ClaimContent, val evidence: List<DraftEvidence>)

/** 문장, 범위, 유형이 모두 같아야 같은 주장이다. */
data class ClaimContent(val statement: String, val scope: String, val type: ClaimType) {
    internal val statementProblem: String? get() = textProblem(statement, STATEMENT, CLAIM_TEXT)
    internal val scopeProblem: String? get() = textProblem(scope, SCOPE, CLAIM_TEXT)

    override fun toString() = "ClaimContent(type=$type)"
}

/** [address] 는 답변이 적은 [url] 을 읽기 기록과 견주게 정규화한 주소다. 서버가 읽을 수 없는 모양이면 null. */
class DraftEvidence(url: String, val quote: String, val relation: EvidenceRelation) {
    val address: WebUrl? = WebUrl.parse(url)

    /** 원문과 견줄 인용. 길이나 글자가 틀렸으면 null. NFC 는 결합 문자가 길게 이어진 글에 제곱 시간을 써서 길이부터 본다. */
    val comparable: String?

    /** 원문을 보지 않아도 틀린 이유. 맞으면 null. */
    val quoteProblem: String?

    init {
        val written = textProblem(quote, QUOTE, QUOTE_TEXT)
        comparable = if (written == null) quotable(quote) else null
        // 공백으로 길이만 채운 인용은 어느 원문에나 있다
        val padded = comparable != null && comparable.codePointCount(0, comparable.length) < QUOTE.first
        quoteProblem = written ?: "공백을 줄이면 ${QUOTE.first}자가 되지 않습니다".takeIf { padded }
    }

    /**
     * 같은 근거인지 견줄 자리. 주소나 인용을 읽을 수 없으면 null. 한 주소는 원문 버전 하나로 정해지므로 주소가 같으면 버전도 같다.
     */
    val place: Pair<WebUrl, String>? = if (address == null || comparable == null) null else address to comparable
}

/** 인용과 원문을 견줄 모양. 공백은 하나로 줄이고 NFC 로 맞춘다. 대소문자와 문장부호는 그대로 둔다. */
fun quotable(text: String): String = Normalizer.normalize(text.replace(SPACES, " ").trim(), Normalizer.Form.NFC)

/** 주장 수가 틀린 이유. 맞으면 null. */
fun claimCountProblem(count: Int): String? =
    if (count in CLAIMS) null else "주장은 ${CLAIMS.first}~${CLAIMS.last}개여야 합니다"

/** 주장 하나의 근거 수가 틀린 이유. 맞으면 null. */
fun evidenceCountProblem(count: Int): String? = if (count in EVIDENCE) null else "근거는 ${EVIDENCE.last}개까지입니다"

/** 원문과 견주지 않고 알 수 있는 문제 모두. */
fun ResearchDraft.problems(): List<DraftProblem> = buildList {
    val seen = mutableSetOf<ClaimContent>()
    claims.forEachIndexed { index, claim ->
        fun add(code: DraftProblemCode, reason: String) = add(DraftProblem(code, index, evidence = null, reason))
        if (!seen.add(claim.content)) add(DraftProblemCode.CLAIM_DUPLICATED, "앞의 주장과 문장, 범위, 유형이 같습니다")
        claim.content.statementProblem?.let { add(DraftProblemCode.STATEMENT_INVALID, it) }
        claim.content.scopeProblem?.let { add(DraftProblemCode.SCOPE_INVALID, it) }
        evidenceCountProblem(claim.evidence.size)?.let { add(DraftProblemCode.EVIDENCE_TOO_MANY, it) }
        addAll(claim.evidenceProblems(index))
    }
}

/** 지지하는 근거를 하나도 적지 않은 사실. */
fun ResearchDraft.unsupportedFacts(): List<DraftProblem> = claims.mapIndexedNotNull { index, claim ->
    if (claim.content.type != ClaimType.FACT || claim.evidence.any { it.relation == EvidenceRelation.SUPPORTS }) null
    else DraftProblem(DraftProblemCode.SUPPORT_MISSING, index, evidence = null, "지지하는 근거가 없는 FACT 입니다")
}

private fun DraftClaim.evidenceProblems(claim: Int): List<DraftProblem> = buildList {
    val seen = mutableSetOf<Pair<WebUrl, String>>()
    evidence.forEachIndexed { index, item ->
        fun add(code: DraftProblemCode, reason: String) = add(DraftProblem(code, claim, index, reason))
        if (item.address == null) add(DraftProblemCode.URL_INVALID, "서버가 읽을 수 있는 http 나 https 주소여야 합니다")
        item.quoteProblem?.let { add(DraftProblemCode.QUOTE_INVALID, it) }
        if (item.place?.let(seen::add) == false) {
            add(DraftProblemCode.EVIDENCE_DUPLICATED, "이 주장에 같은 원문의 같은 인용이 이미 있습니다")
        }
    }
}
