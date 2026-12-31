package foundry.domainlayer.discovery.adapter.`in`.web

import foundry.domainlayer.discovery.application.service.ResearchReview
import foundry.domainlayer.discovery.domain.model.EvidenceFinding
import foundry.global.web.InvalidRequestException
import foundry.global.web.parseJsonObject
import foundry.support.Contracts
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/** 본문의 모양을 코드와 `contracts/openapi.yaml` 이 같게 거절하는지 본다. */
class ResearchReviewBodyTest {
    private val id = "11111111-1111-4111-8111-111111111111"
    private val source = """{"sourceVersionId":"$id","sameOriginAs":null}"""
    private val review = """{"claimId":"$id","evidenceIndex":0,"finding":"DIRECT","locatorConfirmed":true,""" +
        """"rightsConfirmed":false,"expiresAt":null}"""

    private fun body(revision: String = "1", sources: String = "[$source]", reviews: String = "[$review]") =
        """{"researchRevision":$revision,"sources":$sources,"reviews":$reviews}"""

    private fun parse(body: String): ResearchReview = parseJsonObject(body.toByteArray(), ::reviewProblems).toReview()

    private fun problems(body: String) =
        assertThrows(InvalidRequestException::class.java) { parse(body) }.details.map { it.path }

    private fun violates(body: String) =
        Contracts.violations(Contracts.openApiSchema("ResearchReviewCreate"), Contracts.json.readTree(body)).isNotEmpty()

    @Test
    fun `values are read as written`() {
        val linked = source.replace("null", "\"$id\"")
        val dated = review.replace("null", "\"2027-01-01T00:00:00.5Z\"").replace("DIRECT", "REFUTES").replace(":0,", ":49,")
        val text = body(revision = "7", sources = "[$source,$linked]", reviews = "[$review,$dated]")
        val read = parse(text)
        assertEquals(7, read.researchRevision)
        assertEquals(listOf(null, UUID.fromString(id)), read.sources.map { it.sameOriginAs })
        assertEquals(listOf(EvidenceFinding.DIRECT, EvidenceFinding.REFUTES), read.reviews.map { it.finding })
        assertEquals(listOf(0, 49), read.reviews.map { it.evidenceIndex })
        assertEquals(true to false, read.reviews[0].let { it.locatorConfirmed to it.rightsConfirmed })
        assertNull(read.reviews[0].expiresAt)
        assertEquals(Instant.parse("2027-01-01T00:00:00.5Z"), read.reviews[1].expiresAt)
        assertEquals(listOf(false, false), listOf(text, body(sources = "[]")).map(::violates))
        assertTrue(parse(body(sources = "[]")).sources.isEmpty())
    }

    @Test
    fun `omitted or malformed values are refused where they are`() {
        val wrong = mapOf(
            """{}""" to listOf("/researchRevision", "/sources", "/reviews"),
            body(revision = "0") to listOf("/researchRevision"),
            body(revision = "1.0") to listOf("/researchRevision"),
            body(reviews = "[]") to listOf("/reviews"),
            body(reviews = "{}") to listOf("/reviews"),
            body(reviews = "[1]") to listOf("/reviews/0"),
            // 빠뜨린 null 을 "따로 된 원자료"나 "기한 없음"으로 읽지 않는다
            body(sources = """[{"sourceVersionId":"$id"}]""") to listOf("/sources/0/sameOriginAs"),
            body(reviews = "[${review.replace(",\"expiresAt\":null", "")}]") to listOf("/reviews/0/expiresAt"),
            body(reviews = "[$review,${review.replace(":0,", ":-1,")}]") to listOf("/reviews/1/evidenceIndex"),
            body(reviews = "[${review.replace("DIRECT", "SUPPORTED")}]") to listOf("/reviews/0/finding"),
            body(reviews = "[${review.replace("true", "\"true\"")}]") to listOf("/reviews/0/locatorConfirmed"),
            body(reviews = "[${review.replace("null", "\"2027-01-01T00:00:00+09:00\"")}]") to listOf("/reviews/0/expiresAt"),
            // 교체 여부와 검증 상태는 서버가 정한다
            body(reviews = "[${review.replaceFirst("{", "{\"superseded\":false,")}]") to listOf("/reviews/0/superseded"),
            body().replaceFirst("{", "{\"verificationStatus\":\"SUPPORTED\",") to listOf("/verificationStatus"),
        )
        // 1.0 은 JSON Schema 의 정수다
        wrong.forEach { (body, paths) ->
            assertEquals(paths, problems(body), body)
            if ("1.0" !in body) assertTrue(violates(body), body)
        }
        assertEquals(listOf("/reviews/0/expiresAt"), problems(body(reviews = "[${review.replace("null", "\"2027-02-30T00:00:00Z\"")}]")))
        assertEquals(100, problems(body(reviews = List(200) { "{}" }.joinToString(",", "[", "]"))).size)
    }

    @Test
    fun `three hundred reviews fit in one body`() {
        val dated = review.replace("null", "\"2027-01-01T00:00:00Z\"").replace("DIRECT", "AUTHORITATIVE")
        val text = body(reviews = List(300) { dated.replace(":0,", ":${it % 50},") }.joinToString(",", "[", "]"))
        assertTrue(text.toByteArray().size <= 64 * 1024)
        assertEquals(300, parse(text).reviews.size)
    }
}
