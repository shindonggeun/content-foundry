package foundry.domainlayer.discovery.domain.model

import foundry.domainlayer.discovery.domain.model.DraftProblemCode.CLAIM_DUPLICATED
import foundry.domainlayer.discovery.domain.model.DraftProblemCode.CLAIM_NOT_RESEARCHED
import foundry.domainlayer.discovery.domain.model.DraftProblemCode.EVIDENCE_DUPLICATED
import foundry.domainlayer.discovery.domain.model.DraftProblemCode.EVIDENCE_TOO_MANY
import foundry.domainlayer.discovery.domain.model.DraftProblemCode.QUOTE_INVALID
import foundry.domainlayer.discovery.domain.model.DraftProblemCode.QUOTE_NOT_FOUND
import foundry.domainlayer.discovery.domain.model.DraftProblemCode.SCOPE_INVALID
import foundry.domainlayer.discovery.domain.model.DraftProblemCode.STATEMENT_INVALID
import foundry.domainlayer.discovery.domain.model.DraftProblemCode.SUPPORT_MISSING
import foundry.domainlayer.discovery.domain.model.DraftProblemCode.URL_INVALID
import foundry.domainlayer.discovery.domain.model.EvidenceRelation.REFUTES
import foundry.domainlayer.discovery.domain.model.EvidenceRelation.SUPPORTS
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

private const val URL = "https://example.org/report"
private const val QUOTE = "수리선이 케이블을 끌어올려 다시 잇는다."

/** P2-66, P2-67. 저장할 수 없는 이유의 코드와 위치, 보류한 실행에 남기는 주장. 원문과 견주는 문제는 ResearchHandlerTest 가 본다. */
class ResearchDraftTest {
    @Test
    fun `every problem has a code and a place`() {
        val fine = claim("괜찮은 주장")
        val cited = listOf(evidence(url = "ftp://example.org/"), evidence(quote = "짧다"), evidence(), evidence())
        val wrong = claim("두\n줄", scope = "", evidence = cited)
        val many = claim("많은 주장", evidence = List(51) { evidence(url = "$URL/$it") })
        assertEquals(
            listOf(
                Triple(CLAIM_DUPLICATED, "claims/1", 1 to null),
                Triple(STATEMENT_INVALID, "claims/2/statement", 2 to null), Triple(SCOPE_INVALID, "claims/2/scope", 2 to null),
                Triple(URL_INVALID, "claims/2/evidence/0/url", 2 to 0), Triple(QUOTE_INVALID, "claims/2/evidence/1/quote", 2 to 1),
                Triple(EVIDENCE_DUPLICATED, "claims/2/evidence/3", 2 to 3), Triple(EVIDENCE_TOO_MANY, "claims/3/evidence", 3 to null),
            ),
            ResearchDraft(listOf(fine, fine, wrong, many)).problems().map { Triple(it.code, it.path, it.claim to it.evidence) },
        )
    }

    /** 반박이나 배경만 적은 사실도 지지하는 근거가 없는 것이다. 의견에는 근거가 없어도 된다. */
    @Test
    fun `only facts need support`() {
        val others = listOf(EvidenceRelation.REFUTES, EvidenceRelation.CONTEXT).map { evidence(relation = it) }
        val draft = ResearchDraft(
            listOf(
                claim("사실"), claim("근거 없는 사실", evidence = emptyList()), claim("반박과 배경만 있는 사실", evidence = others),
                claim("의견", type = ClaimType.OPINION, evidence = emptyList()),
            ),
        )
        val missing = draft.unsupportedFacts()
        assertEquals(listOf("claims/1/evidence", "claims/2/evidence"), missing.map { it.path })
        assertEquals(setOf(SUPPORT_MISSING to null), missing.map { it.code to it.evidence }.toSet())
    }

    /** 공백만 다르면 같은 주장이고 처음 답변의 글자로 저장한다. 글자가 틀린 주장은 고쳐 쓰지 못하고 빼야 한다. */
    @Test
    fun `a rewritten claim is one of the first claims`() {
        val first = ResearchDraft(listOf(claim("같은 주장"), claim("두\n줄"), claim("가정", type = ClaimType.ASSUMPTION), claim("범위", scope = "")))
        val rewritten = ResearchDraft(
            listOf(
                claim("같은  주장", scope = " 범위 "), claim("같은 주장", scope = "다른 범위"), claim("같은 주장", type = ClaimType.OPINION),
                claim("같은 주장."), claim("두 줄"), claim("범위"), claim("두\n줄"),
            ),
        )
        val found = rewritten.claimsNotIn(first)
        assertEquals((1..5).map { "claims/$it" }, found.map { it.path })
        assertEquals(setOf(CLAIM_NOT_RESEARCHED), found.map { it.code }.toSet())
        assertEquals(listOf("claims/6/statement"), rewritten.problems().map { it.path })

        val restored = rewritten.restoredFrom(first) { true }
        assertEquals(listOf(first.claims[0].content) + rewritten.claims.drop(1).map { it.content }, restored.claims.map { it.content })
    }

    /** 뒤집은 반박은 제자리에서 되돌리고 뺀 것은 뒤에 붙인다. 되풀이한 주장을 하나로 줄여도 어느 쪽의 반박도 잃지 않는다. */
    @Test
    fun `confirmed refutations of the first claims come back`() {
        fun refuting(name: String) = evidence(quote = "$name 반박하는 원문의 문장이다.", relation = REFUTES)
        fun quotes(claim: DraftClaim) = claim.evidence.map { it.quote.substringBefore(' ') to it.relation }
        val absent = refuting("없는")
        val first = ResearchDraft(
            listOf(
                claim("주장", evidence = listOf(evidence(), refuting("하나"), refuting("둘"), absent)),
                claim("주장", evidence = listOf(refuting("둘"), refuting("셋"))), claim("뺀 주장", evidence = listOf(refuting("넷"))),
            ),
        )
        val flipped = evidence(quote = "둘  반박하는 원문의 문장이다.")
        val rewritten = ResearchDraft(listOf(claim("주장", evidence = listOf(flipped, evidence())), claim("새 주장")))
        val restored = rewritten.restoredFrom(first) { it !== absent }
        assertEquals(listOf("둘" to REFUTES, "수리선이" to SUPPORTS, "하나" to REFUTES, "셋" to REFUTES), quotes(restored.claims[0]))
        assertEquals(listOf("수리선이" to SUPPORTS), quotes(restored.claims[1]))
    }

    /** 되돌려 넘치면 저장하지 않고 다시 쓰게 한다. */
    @Test
    fun `a claim full of support still keeps its refutation`() {
        val support = List(50) { evidence(url = "$URL/$it") }
        val first = ResearchDraft(listOf(claim("주장", evidence = support.drop(1) + evidence(relation = REFUTES))))
        val restored = ResearchDraft(listOf(claim("주장", evidence = support))).restoredFrom(first) { true }
        assertEquals(listOf(EVIDENCE_TOO_MANY to "claims/0/evidence"), restored.problems().map { it.code to it.path })
        assertEquals(REFUTES to 51, restored.claims.single().evidence.let { it.last().relation to it.size })
    }

    /** 주장이 없거나 너무 많은 답변은 모양에서 거절한다. 그래서 모든 문제에 주장의 자리가 있다. */
    @Test
    fun `a draft always has claims to point at`() {
        listOf(0, 201).forEach { count ->
            assertThrows(IllegalArgumentException::class.java) { ResearchDraft(List(count) { claim("주장 $it") }) }
        }
        assertEquals(200, ResearchDraft(List(200) { claim("주장 $it") }).claims.size)
    }

    @Test
    fun `held claims keep the first hundred and only the statement`() {
        val draft = ResearchDraft(List(150) { claim("주장 $it") })
        val problems = draft.claims.indices.map { DraftProblem(QUOTE_NOT_FOUND, it, evidence = 0, "이유") }
        val held = draft.heldClaims(problems)
        assertEquals(100, held.size)
        assertEquals((0..99).map { Triple(it, 0, "주장 $it") }, held.map { Triple(it.claim, it.evidence, it.statement) })
        assertEquals(setOf("QUOTE_NOT_FOUND"), held.map { it.reason }.toSet())
    }

    /** 다 들어가지 않는 항목부터 뺀다. 문장을 잘라 넣거나 뒤의 짧은 것을 당겨 담지 않는다. */
    @Test
    fun `a held claim that does not fit ends the list`() {
        val statements = List(12) { "$it" + "가".repeat(1990) } + "짧은 주장"
        val draft = ResearchDraft(statements.map { claim(it) })
        val held = draft.heldClaims(draft.claims.indices.map { DraftProblem(QUOTE_NOT_FOUND, it, evidence = 0, "이유") })
        assertEquals(statements.take(9), held.map { it.statement })
    }

    /** 문장이 틀린 것이 문제면 저장할 수 없는 글자가 들어 있거나 끝없이 길 수 있다. */
    @Test
    fun `a statement that cannot be stored is made storable`() {
        val statements = listOf(
            "두\n줄\t사이" to "두 줄 사이", "\u0000널\uD83D 문자\u202E" to "널 문자", "   " to "",
            "\"\\".repeat(50_000) to "\"\\".repeat(1000), "😀".repeat(3000) to "😀".repeat(2000),
        )
        statements.forEach { (written, stored) ->
            val draft = ResearchDraft(listOf(claim(written)))
            assertTrue(draft.problems().any { it.code == STATEMENT_INVALID })
            assertEquals(listOf(stored), draft.heldClaims(draft.problems().take(1)).map { it.statement })
        }
        // 가장 길게 적히는 문장만 있어도 넷은 담는다
        val longest = ResearchDraft(List(5) { claim("$it" + "\"\\".repeat(50_000)) })
        assertEquals(4, longest.heldClaims(longest.problems()).size)
    }

    private fun claim(
        statement: String, scope: String = "범위", type: ClaimType = ClaimType.FACT, evidence: List<DraftEvidence> = listOf(evidence()),
    ) = DraftClaim(ClaimContent(statement, scope, type), evidence)

    private fun evidence(url: String = URL, quote: String = QUOTE, relation: EvidenceRelation = EvidenceRelation.SUPPORTS) =
        DraftEvidence(url, quote, relation)
}
