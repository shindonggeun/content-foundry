package foundry.domainlayer.discovery.domain.model

import foundry.domainlayer.search.domain.model.oneLine

private const val MAX_CLAIMS = 100

/** `char_length(held_claims::text)` 의 한도. V42 의 CHECK 와 같다. */
private const val MAX_CHARS = 20_000

/** 저장할 수 있는 문장의 길이. 이보다 긴 문장이 남은 이유이면 앞부분만 적는다. */
private const val MAX_STATEMENT = 2000

/** 배열의 `[` 와 `]`, 항목 사이의 `, `. */
private const val BRACKETS = 2
private const val SEPARATOR = 2

/** PostgreSQL 이 jsonb 를 글로 바꾼 모양에서 값을 뺀 글자. */
private const val KEYS = """{"claim": , "reason": "", "evidence": , "statement": ""}""".length

/**
 * 보류한 실행에 남길 [problems]. 앞에서부터 들어가는 데까지 담고, 다 들어가지 않는 항목부터는 뺀다. 답변의 글은 주장의 문장만
 * 담는다. 문장이 틀린 것이 문제일 수 있으므로 저장할 수 있는 한 줄로 바꾸고 자른다. 그래서 문제가 있으면 언제나 하나는 들어간다.
 */
fun ResearchDraft.heldClaims(problems: List<DraftProblem>): List<HeldClaim> {
    var chars = BRACKETS - SEPARATOR
    // 한 주장에 문제가 여럿일 수 있고 문장은 답변 전체만큼 길 수 있다
    val statements = mutableMapOf<Int, String>()
    return problems.asSequence().take(MAX_CLAIMS)
        .map {
            val statement = statements.getOrPut(it.claim) { oneLine(claims[it.claim].content.statement, MAX_STATEMENT) }
            HeldClaim(it.claim, it.evidence, it.code.name, statement)
        }
        .takeWhile {
            chars += SEPARATOR + it.savedChars()
            chars <= MAX_CHARS
        }
        .toList()
}

/** 한 줄로 바꾼 문장에서 JSON 이 두 글자로 적는 것은 따옴표와 역슬래시뿐이다. */
private fun HeldClaim.savedChars(): Int = KEYS + claim.toString().length + evidence.toString().length + reason.length +
    statement.codePointCount(0, statement.length) + statement.count { it == '"' || it == '\\' }
