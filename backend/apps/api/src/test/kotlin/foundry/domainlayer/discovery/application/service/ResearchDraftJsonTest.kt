package foundry.domainlayer.discovery.application.service

import foundry.domainlayer.discovery.domain.model.hasPart
import foundry.domainlayer.discovery.domain.model.quotable
import foundry.support.Contracts
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.time.Duration
import kotlin.random.Random

private const val URL = "https://example.org/report"
private const val QUOTE = "수리선이 케이블을 끌어올린다."

/** P2-39: 답변 속의 주장과 인용을 읽는 규칙. 원문과의 대조는 `ResearchDraftPostgresTest` 가 본다. */
class ResearchDraftJsonTest {
    @Test
    fun `claims are read as they are written`() {
        val draft = readResearchDraft(Contracts.read("fixtures/research-draft.valid.json")[1]).value!!
        assertEquals(listOf(3, 0), draft.claims.map { it.evidence.size })
        assertEquals("얕은 바다에서는 잠수부가 직접\n잇기도 한다.", draft.claims[0].evidence[1].quote)
        assertEquals("ClaimContent(type=QUESTION)", draft.claims[1].content.toString(), "로그에 문장을 남기지 않는다")
    }

    /** 스키마 파일과 읽는 코드가 같은 곳을 거절한다. */
    @TestFactory
    fun `schema and code agree`(): List<DynamicTest> {
        val schema = Contracts.schema("research-draft.schema.json")
        val valid = Contracts.read("fixtures/research-draft.valid.json").values().mapIndexed { index, it -> "valid $index" to it }
        val invalid = Contracts.read("fixtures/research-draft.invalid.json").values().map { it["name"].asString() to it["instance"] }
        return (valid + invalid + edges()).map { (name, draft) ->
            dynamicTest(name) { assertEquals(Contracts.violations(schema, draft), readResearchDraft(draft).problems.keys) }
        }
    }

    @Test
    fun `wrong shapes are listed with their reasons`() {
        assertProblems(
            """{"status":1,"claims":["a",{"statement":1,"type":"SURE","verificationStatus":"SUPPORTED","evidence":[1,{"url":null}]}]}""",
            "/status" to "모르는 필드입니다",
            "/claims/0" to "객체여야 합니다",
            "/claims/1/verificationStatus" to "모르는 필드입니다",
            "/claims/1/statement" to "문자열이어야 합니다",
            "/claims/1/scope" to "필수입니다",
            "/claims/1/type" to "FACT, QUESTION, OPINION, ASSUMPTION, ANALOGY 중 하나여야 합니다",
            "/claims/1/evidence/0" to "객체여야 합니다",
            "/claims/1/evidence/1/url" to "필수입니다",
            "/claims/1/evidence/1/quote" to "필수입니다",
            "/claims/1/evidence/1/relation" to "필수입니다",
        )
        assertProblems("""{"claims":[]}""", "/claims" to "주장은 1~200개여야 합니다")
    }

    @Test
    fun `text that cannot be stored is refused where it is`() {
        val wrong = "공백만 있거나 쓸 수 없는 문자가 있습니다"
        assertProblems(draft(claim(statement = "두\\n줄")), "/claims/0/statement" to wrong)
        assertProblems(draft(claim(statement = "숨김\\uDB40\\uDC41")), "/claims/0/statement" to wrong)
        assertProblems(draft(claim(evidence(quote = "방향을 뒤집는 글자\\u202E"))), "/claims/0/evidence/0/quote" to wrong)
        assertProblems(
            draft(claim(statement = "\\u1100\\u1161")), "/claims/0/statement" to "NFC 로 정규화한 글자여야 합니다",
        )
        assertProblems(
            draft(claim(evidence(quote = "선이" + " ".repeat(20)))),
            "/claims/0/evidence/0/quote" to "공백을 줄이면 10자가 되지 않습니다",
        )
        assertEquals(emptyMap<String, String>(), read(draft(claim(evidence(quote = "수리선이\\n케이블을 잇는다.")))).problems)
    }

    @Test
    fun `repeated claims and quotes are refused at the second one`() {
        assertProblems(
            draft(claim(), claim(type = "OPINION"), claim()), "/claims/2" to "앞의 주장과 문장, 범위, 유형이 같습니다",
        )
        // 주소는 정규화하고 인용은 견줄 모양으로 맞춰 본다. 관계가 달라도 같은 인용이다
        val again = evidence(url = "https://EXAMPLE.org/report#2", quote = QUOTE.replace(" ", "\\n"), relation = "REFUTES")
        assertProblems(
            draft(claim(evidence(), evidence(url = "$URL/2"), again)),
            "/claims/0/evidence/2" to "이 주장에 같은 원문의 같은 인용이 이미 있습니다",
        )
        // 다른 주장이 같은 인용을 쓰는 것은 괜찮다
        assertTrue(read(draft(claim(evidence()), claim(evidence(), scope = "다른 범위"))).problems.isEmpty())
    }

    @Test
    fun `problems are answered up to one hundred`() {
        val empty = List(50) { "{}" }.joinToString(",")
        val claims = List(200) { """{"evidence":[$empty]}""" }.joinToString(",")
        assertEquals(100, read("""{"claims":[$claims]}""").problems.size)
        assertEquals(100, read(draft(*Array(200) { claim(statement = "") })).problems.size)
    }

    /** 답변 하나를 결합 문자로 채워도 길이에서 끝나고 정규화하지 않는다. */
    @Test
    fun `long combining marks end quickly`() {
        val marks = "\u0315\u0300".repeat(45_000)
        assertTimeoutPreemptively(Duration.ofSeconds(3)) {
            assertEquals(setOf("/claims/0/evidence/0/quote"), read(draft(claim(evidence(quote = marks)))).problems.keys)
        }
    }

    /** 스키마가 다 적지 못한 규칙. 읽을 수 없는 주소는 읽은 기록도 있을 수 없다. */
    @Test
    fun `address the server cannot read is refused`() {
        listOf(
            "https://127.0.0.1/", "https://localhost/", "https://example.org:8443/", "https://example.org/%zz",
            "https://example.org/" + "가".repeat(300),
        ).forEach {
            assertProblems(
                draft(claim(evidence(url = it))),
                "/claims/0/evidence/0/url" to "서버가 읽을 수 있는 http 나 https 주소여야 합니다",
            )
        }
    }

    @Test
    fun `part is found as contains finds it`() {
        val random = Random(48)
        fun text(length: Int) = String(CharArray(length) { "가나a"[random.nextInt(3)] })
        repeat(20_000) {
            val body = text(random.nextInt(30))
            val part = text(random.nextInt(7))
            assertEquals(body.contains(part), body.hasPart(part), "$body / $part")
        }
    }

    /** 같은 글자가 반복되는 원문. `contains` 는 한 바퀴에 약 3초가 걸려, 열 바퀴를 돌아 한도로 가른다. */
    @Test
    fun `repeated letters are compared quickly`() {
        val body = "가".repeat(100_000)
        val quotes = List(90) { "가".repeat(999) + ('나' + it) }
        assertTimeoutPreemptively(Duration.ofSeconds(10)) {
            repeat(10) { quotes.forEach { assertFalse(body.hasPart(it)) } }
        }
        assertTrue(body.hasPart("가".repeat(1000)))
    }

    @Test
    fun `quote is compared by its letters`() {
        val body = quotable("첫 줄이다.\n수리선이  케이블을\u00A0끌어올린다.\r\n\u1100\u1161 끝, Cable.")
        listOf(QUOTE, "\n수리선이 케이블을\n\n끌어올린다.\t", "이다. 수리선이", "\uAC00 끝").forEach { assertTrue(quotable(it) in body, it) }
        listOf("수리선이케이블을", "수리선이 케이블을 끌어올린다!", "cable", "수리선이 … 끌어올린다.").forEach { assertFalse(quotable(it) in body, it) }
    }

    /** 글자 필드마다 한도와 그다음 길이, 빈 값, 공백, 다른 종류. 배열은 한도와 그다음 수. */
    private fun edges(): List<Pair<String, JsonNode>> {
        val limits = mapOf("/claims/0/statement" to 2000, "/claims/0/scope" to 1000, "/claims/0/evidence/0/quote" to 1000)
        val texts = limits.flatMap { (path, limit) ->
            mapOf(
                "$limit" to "😀".repeat(limit), "${limit + 1}" to "😀".repeat(limit + 1), "empty" to "", "blank" to " ".repeat(10),
                "number" to 1, "null" to null,
            ).map { (name, value) -> "$path $name" to change(path, value) }
        }
        val quotes = listOf(9, 10).map { "quote $it" to change("/claims/0/evidence/0/quote", "가".repeat(it)) }
        val urls = listOf(
            "https://a.org/" + "b".repeat(2034), "https://a.org/" + "b".repeat(2035), "ftp://example.org/",
            "https://example.org/wiki/해저_케이블?q=수리#절", "HTTPS://EXAMPLE.org:443/a?b=c#d", "https://해저.org/", "https://example.org/a b", "", "https://",
        ).map { "url ${it.take(40)} ${it.length}" to change("/claims/0/evidence/0/url", it) }
        val counts = listOf(200, 201).map { count -> "$count claims" to json(draft(*Array(count) { claim(scope = "범위 $it") })) } +
            listOf(50, 51).map { count ->
                "$count evidence" to json(draft(claim(*Array(count) { evidence(url = "$URL/$it") })))
            }
        return texts + quotes + urls + counts
    }

    private fun change(path: String, value: Any?): JsonNode {
        val draft = json(draft(claim(evidence())))
        (draft.at(path.substringBeforeLast("/")) as ObjectNode)
            .set(path.substringAfterLast("/"), Contracts.json.valueToTree<JsonNode>(value))
        return draft
    }

    private fun evidence(url: String = URL, quote: String = QUOTE, relation: String = "SUPPORTS") =
        """{"url":"$url","quote":"$quote","relation":"$relation"}"""

    private fun claim(
        vararg evidence: String,
        statement: String = "해저 케이블은 수리선이 잇는다.",
        scope: String = "해저 광케이블",
        type: String = "FACT",
    ) = """{"statement":"$statement","scope":"$scope","type":"$type","evidence":[${evidence.joinToString(",")}]}"""

    private fun draft(vararg claims: String) = """{"claims":[${claims.joinToString(",")}]}"""

    private fun json(text: String): JsonNode = Contracts.json.readTree(text)

    private fun read(text: String) = readResearchDraft(json(text))

    private fun assertProblems(text: String, vararg problems: Pair<String, String>) {
        val reading = read(text)
        assertNull(reading.value)
        assertEquals(problems.toList(), reading.problems.toList())
    }
}
