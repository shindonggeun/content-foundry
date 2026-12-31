package foundry.domainlayer.discovery.domain.model

/**
 * 다시 쓴 이 답변을 처음 조사한 답변 [first] 에 맞춘 것. 다시 쓰기는 확인되지 않은 것을 빼거나 근거를 바로잡는 일이라, 원문으로
 * [confirmed] 된 반박은 모델이 뺐거나 다른 관계로 바꿨어도 되돌린다. 뺀 것은 뒤에 붙이고 바꾼 것은 제자리에서 되돌려, 답변이 적은
 * 근거의 순서는 그대로다. [first] 에 같은 주장이 되풀이됐으면 그 반박을 모두 모은다.
 *
 * 공백만 다른 주장은 [first] 의 글자로 되돌린다. 그대로 두면 직전 회차의 같은 주장에서 이어져야 할 반박과 검토를 놓친다.
 * [first] 에 없는 주장은 건드리지 않는다. [claimsNotIn] 이 알린다.
 */
fun ResearchDraft.restoredFrom(first: ResearchDraft, confirmed: (DraftEvidence) -> Boolean): ResearchDraft {
    val researched = first.researched()
    return ResearchDraft(
        claims.map { claim ->
            val same = researched[claim.content.comparable()] ?: return@map claim
            val refuting = same.flatMap { it.evidence }
                .filter { it.relation == EvidenceRelation.REFUTES && confirmed(it) }
                .associateBy { it.place }
            val present = claim.evidence.map { it.place }.toSet()
            val missing = refuting.filterKeys { it !in present }.values
            DraftClaim(same.first().content, claim.evidence.map { refuting[it.place] ?: it } + missing)
        },
    )
}

/** [first] 에 문장, 범위, 유형이 같은 주장이 없는 주장. 글자나 길이가 틀린 주장은 [problems] 가 알린다. */
fun ResearchDraft.claimsNotIn(first: ResearchDraft): List<DraftProblem> {
    val researched = first.researched()
    return claims.mapIndexedNotNull { index, claim ->
        val content = claim.content.comparable()
        if (content == null || content in researched) null
        else DraftProblem(
            DraftProblemCode.CLAIM_NOT_RESEARCHED, index, evidence = null, "처음 조사한 답변에 문장, 범위, 유형이 같은 주장이 없습니다",
        )
    }
}

private fun ResearchDraft.researched(): Map<ClaimContent, List<DraftClaim>> = buildMap<ClaimContent, MutableList<DraftClaim>> {
    claims.forEach { claim -> claim.content.comparable()?.let { getOrPut(it, ::mutableListOf) += claim } }
}

/** 공백을 맞춘 모양. 글자나 길이가 틀렸으면 null 이라 어느 주장과도 같지 않다. */
private fun ClaimContent.comparable(): ClaimContent? =
    if (statementProblem != null || scopeProblem != null) null else ClaimContent(quotable(statement), quotable(scope), type)
