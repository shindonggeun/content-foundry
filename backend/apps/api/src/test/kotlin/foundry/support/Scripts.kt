package foundry.support

import foundry.domainlayer.content.domain.model.ContentState
import foundry.domainlayer.content.domain.model.RevisionDraft
import org.junit.jupiter.api.Assertions.assertEquals
import org.springframework.jdbc.core.simple.JdbcClient
import tools.jackson.databind.JsonNode
import java.net.http.HttpResponse
import java.util.UUID

/** 편집 요청의 본문. 없는 프롬프트는 null 로 적는다. */
fun RevisionDraft.toBody(): String = Contracts.json.writeValueAsString(this)

/** [ifMatch] 가 null 이면 헤더를 보내지 않는다. */
fun editContent(
    port: Int,
    session: TestSession,
    content: Any,
    body: String,
    ifMatch: String? = "\"1\"",
): HttpResponse<String> = request(
    port, "PATCH", "/api/v1/contents/$content", *session.headers,
    *(ifMatch?.let { arrayOf("If-Match", it) } ?: emptyArray()), body = body,
)

fun decideScript(
    port: Int,
    session: TestSession,
    revision: Any,
    body: String,
    key: String = randomKey(),
): HttpResponse<String> = request(
    port, "POST", "/api/v1/revisions/$revision/script-approvals", *session.headers, "Idempotency-Key", key, body = body,
)

fun requestScriptReview(
    port: Int,
    session: TestSession,
    revision: Any,
    body: String,
    key: String = randomKey(),
): HttpResponse<String> = request(
    port, "POST", "/api/v1/revisions/$revision/script-review-requests", *session.headers, "Idempotency-Key", key, body = body,
)

fun decideEvidence(
    port: Int,
    session: TestSession,
    topic: Any,
    body: String,
    key: String = randomKey(),
): HttpResponse<String> = request(
    port, "POST", "/api/v1/topics/$topic/evidence-approvals", *session.headers, "Idempotency-Key", key, body = body,
)

/** API 를 거치지 않고 상태만 바꾼다. version 은 그대로다. */
fun JdbcClient.setContentState(content: UUID, state: ContentState) {
    sql("UPDATE contents SET state = ? WHERE id = ?").params(state.name, content).update()
}

/** 상태와 계약의 [schema] 를 확인하고 본문을 돌려준다. */
fun HttpResponse<String>.json(schema: String, status: Int = 200): JsonNode {
    assertEquals(status, statusCode(), body())
    val body = Contracts.json.readTree(body())
    assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema(schema), body))
    return body
}
