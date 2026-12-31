package foundry.domainlayer.conversation.application.service

import foundry.domainlayer.discovery.domain.model.DraftProblem
import foundry.domainlayer.discovery.domain.model.DraftProblemCode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** P2-66. 서버가 만드는 조사 질문. 무엇이 실제로 가는지는 ResearchHandlerTest 가 본다. */
class ResearchQuestionsTest {
    /** 대화는 10,000자까지만 저장한다. 넘으면 다시 쓰기를 보내지 못하고 실패만 되풀이한다. */
    @Test
    fun `the longest rewrite question can be stored`() {
        // 문제에 적는 가장 긴 이유와 가장 긴 위치
        val reason = "직전 회차의 반박 근거 50개를 이어 붙이면 너무 많습니다. 근거는 50개까지입니다"
        val problems = List(10_000) { DraftProblem(DraftProblemCode.QUOTE_NOT_FOUND, claim = 199, evidence = 49, reason) }
        val question = rewriteQuestion(Int.MAX_VALUE, problems)
        assertTrue(question.length in 8_000..10_000, "${question.length}")
        assertEquals(100, question.lines().count { it.startsWith("- claims/") })
        assertTrue(question.endsWith("이 밖에 9900개가 더 있어 앞의 100개만 적었습니다."))
        assertTrue("이 밖에" !in rewriteQuestion(2, problems.take(100)))
        // 공용 형식의 설명은 처음 조사에 맞춘 것이라, 그 뒤에 이번 규칙이 앞선다고 적는다
        assertTrue(question.indexOf("claims 는 1~200개") in 0..question.indexOf("위의 규칙을 따릅니다"))
    }

    /** 확인할 때 이 줄로 원문을 읽은 답변을 찾는다. 주제나 문제에 적힌 글은 읽지 않는다. */
    @Test
    fun `the answer that read the pages is found in the first line only`() {
        val question = rewriteQuestion(researchedBy = 12, emptyList())
        assertEquals(12, researchedBy(question))
        assertEquals(null, researchedBy(researchQuestion(title = question, brief = question)))
        assertEquals(null, researchedBy("앞에 더한 줄\n$question"))
        assertEquals(null, researchedBy(question.replaceFirst("12", "12번째")))
    }
}
