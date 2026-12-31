package foundry.global.web

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.support.ApiServerTest
import foundry.support.Contracts
import foundry.support.FakeAuthStore
import foundry.support.TestSession
import foundry.support.assertError
import foundry.support.createChannel
import foundry.support.createContent
import foundry.support.createTopic
import foundry.support.decideEvidence
import foundry.support.decideScript
import foundry.support.randomKey
import foundry.support.request
import foundry.support.requestScriptReview
import foundry.support.sendHead
import foundry.support.sendMessage
import foundry.support.startDiscovery
import foundry.support.stopAnswer
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import tools.jackson.core.json.JsonWriteFeature
import tools.jackson.databind.node.ObjectNode
import java.util.UUID

/** 로그인한 사용자가 받는 오류도 모두 `Error` 스키마를 따른다. */
@ApiServerTest
class ApiErrorContractTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val store: FakeAuthStore,
    private val passwords: PasswordHasher,
) {
    private lateinit var admin: TestSession
    private val valid = """{"slug":"it-science","locale":"ko-KR","zoneId":"Asia/Seoul"}"""

    @BeforeEach
    fun login() {
        admin = store.addUser(passwords, admin = true).openSession(port)
    }

    @ParameterizedTest
    @CsvSource(
        "GET, /no-such-path",
        "GET, /",
        "GET, /error",
        "GET, /actuator/env",
        // 지표는 다른 포트에만 있다
        "GET, /actuator/prometheus",
        "GET, /actuator/metrics",
        "GET, /metrics",
        "GET, /api/v1/auth/login",
        "DELETE, /api/v1/channels",
        "POST, /actuator/health",
    )
    fun `unknown paths and methods are not found`(method: String, path: String) =
        assertError(404, "RESOURCE_NOT_FOUND", request(port, method, path, *admin.headers))

    @Test
    fun `request rejected by the firewall is a bad request`() =
        assertError(400, "VALIDATION_FAILED", request(port, "GET", "/api/v1/channels;x=1", *admin.headers))

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            """'' | ''""",
            """'{' | ''""",
            """'[]' | ''""",
            """'null' | ''""",
            """'{"slug":"a"} {}' | ''""",
            """'{"slug":"a","slug":"b","locale":"ko-KR","zoneId":"Asia/Seoul"}' | ''""",
            """'{}' | '/slug,/locale,/zoneId'""",
            """'{"slug":"a","locale":null,"zoneId":1}' | '/locale,/zoneId'""",
            """'{"slug":"a","locale":"ko-KR","zoneId":"Asia/Seoul","x/y":1}' | '/x~1y'""",
            """'{"slug":"Not Valid","locale":"k","zoneId":""}' | '/slug,/locale,/zoneId'""",
            """'{"slug":"a\n","locale":"ko-KR","zoneId":"Asia/Seoul"}' | '/slug'""",
        ],
    )
    fun `malformed bodies name every wrong field`(body: String, paths: String) =
        assertError(400, "VALIDATION_FAILED", post(body), *paths.split(",").toTypedArray())

    @Test
    fun `unknown fields are reported up to a limit`() {
        val fields = (10..99).joinToString(",") { "\"x$it\":1" }
        val response = post("""{"slug":"Not Valid",$fields}""")
        val reported = (10..19).map { "/x$it" } + listOf("/slug", "/locale", "/zoneId")
        assertError(400, "VALIDATION_FAILED", response, *reported.toTypedArray())
    }

    @Test
    fun `field names and the number of values have a limit`() {
        val name = "a".repeat(1000)
        assertError(400, "VALIDATION_FAILED", post("""{"$name":1}"""), "/$name", "/slug", "/locale", "/zoneId")
        assertError(400, "VALIDATION_FAILED", post("""{"${name}a":1}"""), "")
        assertError(400, "VALIDATION_FAILED", post("""{"slug":[${"1,".repeat(10_000)}1]}"""), "")
    }

    @Test
    fun `oversized body and other content types are refused`() {
        assertError(400, "VALIDATION_FAILED", post(valid + " ".repeat(64 * 1024)), "")
        val headers = arrayOf(*admin.headers, "Idempotency-Key", randomKey())
        listOf("text/plain", "application/x-www-form-urlencoded").forEach {
            val response = request(port, "POST", "/api/v1/channels", *headers, body = valid, contentType = it)
            assertError(400, "VALIDATION_FAILED", response)
        }
    }

    @Test
    fun `one well formed idempotency key is required`() {
        listOf(
            emptyList(),
            listOf(randomKey(), randomKey()),
            listOf("short"),
            listOf("k".repeat(129)),
            listOf("has space in it"),
        ).forEach { keys ->
            val headers = admin.headers + keys.flatMap { listOf("Idempotency-Key", it) }
            val response = request(port, "POST", "/api/v1/channels", *headers, body = valid)
            assertError(400, "VALIDATION_FAILED", response, "Idempotency-Key")
        }
    }

    /** H2 에는 테이블이 없어서, 조회까지 가면 500 이다. */
    @ParameterizedTest
    @ValueSource(strings = ["not-a-uuid", "1-1-1-1-1", "00000000-0000-4000-8000-00000000000A", "%20"])
    fun `path ids are lower case uuids`(id: String) {
        assertError(400, "VALIDATION_FAILED", request(port, "GET", "/api/v1/jobs/$id", *admin.headers), "jobId")
        listOf("retry", "cancel", "reconcile").forEach {
            assertError(400, "VALIDATION_FAILED", postJob("$id/$it", """{"resolution":"ABANDON","status":"READY","dispatchGeneration":1}"""), "jobId")
        }
        assertError(400, "VALIDATION_FAILED", startDiscovery(port, admin, id), "channelId")
        listOf("GET" to "", "GET" to "/content", "PUT" to "/content", "POST" to "/complete").forEach { (method, path) ->
            val response = request(port, method, "/api/v1/assets/$id$path", *admin.headers, "Idempotency-Key", randomKey())
            assertError(400, "VALIDATION_FAILED", response, "assetId")
        }
        assertError(400, "VALIDATION_FAILED", createTopic(port, admin, id), "channelId")
        assertError(400, "VALIDATION_FAILED", createContent(port, admin, id), "topicId")
        assertError(400, "VALIDATION_FAILED", startResearch("""{"subjectVersion":0}""", id), "topicId")
        assertError(400, "VALIDATION_FAILED", get("/api/v1/channels/$id/contents"), "channelId")
        assertError(400, "VALIDATION_FAILED", get("/api/v1/contents/$id"), "contentId")
        assertError(400, "VALIDATION_FAILED", get("/api/v1/contents/$id/revisions/1"), "contentId")
        assertError(400, "VALIDATION_FAILED", get("/api/v1/channels/$id/conversations"), "channelId")
        assertError(400, "VALIDATION_FAILED", get("/api/v1/conversations/$id"), "conversationId")
        assertError(400, "VALIDATION_FAILED", sendMessage(port, admin, id), "conversationId")
        assertError(400, "VALIDATION_FAILED", stopAnswer(port, admin, id, UUID.randomUUID()), "conversationId")
        assertError(400, "VALIDATION_FAILED", stopAnswer(port, admin, UUID.randomUUID(), id), "messageId")
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            """'[]' | ''""",
            """'{"text":"질문","x":1}' | '/x'""",
            """'{}' | '/text'""",
            """'{"text":null}' | '/text'""",
            """'{"text":""}' | '/text'""",
            """'{"text":" \n\t\u3000"}' | '/text'""",
            // 줄바꿈과 탭 말고는 제어 문자를 받지 않는다
            """'{"text":"a\rb"}' | '/text'""",
            """'{"text":"a\u0000b"}' | '/text'""",
            """'{"text":"a\ud83cb"}' | '/text'""",
        ],
    )
    fun `malformed messages are refused before the conversation is read`(body: String, path: String) {
        val conversation = UUID.randomUUID()
        val headers = arrayOf(*admin.headers, "Idempotency-Key", randomKey())
        val response = request(port, "POST", "/api/v1/conversations/$conversation/messages", *headers, body = body)
        assertError(400, "VALIDATION_FAILED", response, path)
    }

    @Test
    fun `message length counts code points`() {
        val conversation = UUID.randomUUID()
        val tooLong = sendMessage(port, admin, conversation, text = "\uD83C\uDFAC".repeat(10_001))
        assertError(400, "VALIDATION_FAILED", tooLong, "/text")
        // H2 에는 테이블이 없어서, 형식이 맞으면 조회까지 가서 500 이다
        assertError(500, "INTERNAL_ERROR", sendMessage(port, admin, conversation, text = "\uD83C\uDFAC".repeat(10_000)))
        assertError(500, "INTERNAL_ERROR", sendMessage(port, admin, conversation, text = "표\t값\n1\t2"))
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            """'{"contentId":"1-1-1-1-1"}' | '/contentId'""",
            """'{"contentId":1,"title":""}' | '/contentId,/title'""",
            """'{"title":"두\n줄"}' | '/title'""",
            """'{"title":" "}' | '/title'""",
            """'{"name":"제목"}' | '/name'""",
        ],
    )
    fun `malformed conversations name every wrong field`(body: String, paths: String) {
        val headers = arrayOf(*admin.headers, "Idempotency-Key", randomKey())
        val response = request(port, "POST", "/api/v1/channels/${UUID.randomUUID()}/conversations", *headers, body = body)
        assertError(400, "VALIDATION_FAILED", response, *paths.split(",").toTypedArray())
    }

    @ParameterizedTest
    @CsvSource(
        "channels/{id}/conversations?contentId=1, contentId",
        "channels/{id}/conversations?cursor=1, cursor",
        "channels/{id}/conversations?limit=0, limit",
        "conversations/{id}?cursor=0, cursor",
        "conversations/{id}?cursor=-1, cursor",
        "conversations/{id}?cursor=1234567890, cursor",
        "conversations/{id}?limit=101, limit",
    )
    fun `conversation list parameters are checked`(path: String, name: String) =
        assertError(400, "VALIDATION_FAILED", get("/api/v1/${path.replace("{id}", "${UUID.randomUUID()}")}"), name)

    /** 정상 본문에서 적은 필드만 바꾼다. 첫 줄은 빈 본문이다. */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            """'{}' | '/channelId,/kind,/mediaType,/sizeBytes,/sha256,/sourceNote'""",
            """'{"channelId":"1-1-1-1-1","kind":"TEXT","mediaType":"","sha256":"ABC"}' | '/channelId,/kind,/mediaType,/sha256'""",
            """'{"sizeBytes":0,"durationMs":0,"sourceNote":" "}' | '/sizeBytes,/durationMs,/sourceNote'""",
            """'{"sizeBytes":"1","durationMs":true}' | '/sizeBytes,/durationMs'""",
            """'{"sizeBytes":1.0,"durationMs":null}' | '/sizeBytes,/durationMs'""",
            """'{"sizeBytes":99999999999999999999,"durationMs":2147483648}' | '/sizeBytes,/durationMs'""",
            // PostgreSQL 이 저장하지 못하는 글자
            """'{"sourceNote":"a\u0000b"}' | '/sourceNote'""",
            """'{"sourceNote":"a\ud800b"}' | '/sourceNote'""",
        ],
    )
    fun `malformed asset fields are named`(fields: String, paths: String) {
        val valid = Contracts.json.readTree(
            """{"channelId":"${UUID.randomUUID()}","kind":"IMAGE","mediaType":"image/png","sizeBytes":1,""" +
                """"sha256":"${"a".repeat(64)}","sourceNote":"출처 \ud83c\udfac\n둘째 줄"}""",
        ) as ObjectNode
        val changed = if (fields == "{}") Contracts.json.createObjectNode() else valid.setAll(Contracts.json.readTree(fields) as ObjectNode)
        // 짝 없는 surrogate 는 UTF-8 로 보낼 수 없어 이스케이프로 적는다
        val body = Contracts.json.writer().with(JsonWriteFeature.ESCAPE_NON_ASCII).writeValueAsString(changed)
        val headers = arrayOf(*admin.headers, "Idempotency-Key", randomKey())
        val response = request(port, "POST", "/api/v1/assets/uploads", *headers, body = body)
        assertError(400, "VALIDATION_FAILED", response, *paths.split(",").toTypedArray())
    }

    @Test
    fun `upload needs a content length`() {
        val upload = "PUT /api/v1/assets/${UUID.randomUUID()}/content HTTP/1.1"
        val session = arrayOf("Cookie: ${admin.cookie}", "X-CSRF-Token: ${admin.csrfToken}")
        listOf("Transfer-Encoding: chunked", "Content-Length: 0").forEach {
            val response = sendHead(port, upload, *session, it)
            assertTrue(response.startsWith("HTTP/1.1 400 ") && "\"Content-Length\"" in response, response)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["0", "-1", "01", "%2B1", "1.0", "one", "2147483648"])
    fun `revision numbers are positive integers`(revisionNo: String) {
        val path = "/api/v1/contents/${UUID.randomUUID()}/revisions/$revisionNo"
        assertError(400, "VALIDATION_FAILED", get(path), "revisionNo")
    }

    @Test
    fun `every new post needs an idempotency key`() {
        val jobs = listOf("retry", "cancel").map { "jobs/${UUID.randomUUID()}/$it" }
        (jobs + "channels/${UUID.randomUUID()}/discovery-runs" + "topics/${UUID.randomUUID()}/contents").forEach {
            assertError(400, "VALIDATION_FAILED", request(port, "POST", "/api/v1/$it", *admin.headers), "Idempotency-Key")
        }
        val narration = "/api/v1/revisions/${UUID.randomUUID()}/narration-jobs"
        val unkeyed = request(port, "POST", narration, *admin.headers, "If-Match", "\"1\"")
        assertError(400, "VALIDATION_FAILED", unkeyed, "Idempotency-Key")
        val topics = "/api/v1/channels/${UUID.randomUUID()}/topics"
        val response = request(port, "POST", topics, *admin.headers, body = """{"title":"a"}""")
        assertError(400, "VALIDATION_FAILED", response, "Idempotency-Key")
        val conversations = "/api/v1/channels/${UUID.randomUUID()}/conversations"
        val messages = "/api/v1/conversations/${UUID.randomUUID()}/messages"
        listOf(conversations to "{}", messages to """{"text":"a"}""").forEach { (path, body) ->
            assertError(400, "VALIDATION_FAILED", request(port, "POST", path, *admin.headers, body = body), "Idempotency-Key")
        }
        val revision = "revisions/${UUID.randomUUID()}"
        listOf(
            "jobs/${UUID.randomUUID()}/reconcile", "$revision/script-approvals", "$revision/script-review-requests", "renders/${UUID.randomUUID()}/approvals",
            "topics/${UUID.randomUUID()}/research-jobs",
        ).forEach {
            val decision = request(port, "POST", "/api/v1/$it", *admin.headers, body = "{}")
            assertError(400, "VALIDATION_FAILED", decision, "Idempotency-Key")
        }
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            """'{}' | '/resolution,/status,/dispatchGeneration'""",
            """'{"resolution":"RETRY","status":"ready","dispatchGeneration":0}' | '/resolution,/status,/dispatchGeneration'""",
            """'{"resolution":null,"status":null,"dispatchGeneration":null}' | '/resolution,/status,/dispatchGeneration'""",
            """'{"resolution":"ABANDON","status":"RUNNING","dispatchGeneration":1}' | '/status'""",
            """'{"resolution":"ABANDON","dispatchGeneration":1}' | '/status'""",
            """'{"resolution":"ABANDON","status":"READY","dispatchGeneration":"1"}' | '/dispatchGeneration'""",
            """'{"resolution":"ABANDON","status":"READY","dispatchGeneration":2147483648}' | '/dispatchGeneration'""",
            """'{"resolution":"ABANDON","status":"READY","dispatchGeneration":1,"reason":"a"}' | '/reason'""",
        ],
    )
    fun `a decision on a job names the status and generation it is about`(body: String, paths: String) =
        assertError(400, "VALIDATION_FAILED", postJob("${UUID.randomUUID()}/reconcile", body), *paths.split(",").toTypedArray())

    /** `{H}` 는 올바른 해시다. 계약도 같은 본문을 거절한다. */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            """'{}' | '/decision,/subjectVersion,/subjectHash'""",
            """'{"decision":"HOLD","subjectVersion":-1,"subjectHash":"A"}' | '/decision,/subjectVersion,/subjectHash'""",
            """'{"decision":null,"subjectVersion":"1","subjectHash":1}' | '/decision,/subjectVersion,/subjectHash'""",
            """'{"decision":"APPROVE","subjectVersion":1,"subjectHash":"{H}","notes":" ","revisionId":"a"}' | '/notes,/revisionId'""",
            """'{"decision":"REJECT","subjectVersion":1.5,"subjectHash":"{H}","notes":""}' | '/subjectVersion,/notes'""",
            """'{"decision":"APPROVE","subjectVersion":1,"subjectHash":"{H}","productionSettingsVersion":0}' | '/productionSettingsVersion'""",
            """'{"decision":"APPROVE","subjectVersion":1,"subjectHash":"{H}","productionSettingsVersion":"1"}' | '/productionSettingsVersion'""",
            """'{"decision":"REJECT","subjectVersion":1,"subjectHash":"{H}","productionSettingsVersion":null}' | '/productionSettingsVersion'""",
            """'{"decision":"REJECT","subjectVersion":1,"subjectHash":"{H}","productionSettingsVersion":2147483648}' | '/productionSettingsVersion'""",
            """'{"decision":"APPROVE","subjectVersion":1,"subjectHash":"{H}","lastDecisionId":1}' | '/lastDecisionId'""",
            """'{"decision":"APPROVE","subjectVersion":1,"subjectHash":"{H}","lastDecisionId":"null"}' | '/lastDecisionId'""",
            """'{"decision":"APPROVE","subjectVersion":1,"subjectHash":"{H}","lastDecisionId":"3F2504E0-4F89-41D3-9A0C-0305E82C3301"}' | '/lastDecisionId'""",
            """'{"decision":"REJECT","subjectVersion":1,"subjectHash":"{H}","lastDecisionId":""}' | '/lastDecisionId'""",
        ],
    )
    fun `script decision is checked before it is looked up`(body: String, paths: String) {
        val sent = body.replace("{H}", "0a".repeat(32))
        val contract = Contracts.violations(Contracts.openApiSchema("ScriptApprovalRequest"), Contracts.json.readTree(sent))
        assertTrue(contract.isNotEmpty(), sent)
        assertError(400, "VALIDATION_FAILED", decideScript(port, admin, UUID.randomUUID(), sent), *paths.split(",").toTypedArray())
    }

    /** 생략, null, ID 는 모두 받는 형식이다. H2 에는 테이블이 없어 형식을 지나면 500 이다. */
    @ParameterizedTest
    @ValueSource(strings = ["", ""","lastDecisionId":null""", ""","lastDecisionId":"3f2504e0-4f89-41d3-9a0c-0305e82c3301""""])
    fun `script decision may say which decision was seen last`(field: String) {
        val sent = """{"decision":"APPROVE","subjectVersion":1,"subjectHash":"${"0a".repeat(32)}"$field}"""
        val contract = Contracts.violations(Contracts.openApiSchema("ScriptApprovalRequest"), Contracts.json.readTree(sent))
        assertTrue(contract.isEmpty(), sent)
        assertError(500, "INTERNAL_ERROR", decideScript(port, admin, UUID.randomUUID(), sent))
    }

    /** `{H}` 는 올바른 해시다. 검수 요청은 대본의 결정에서 본 값 둘만 받는다. */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            """'{}' | '/subjectVersion,/subjectHash'""",
            """'{"subjectVersion":-1,"subjectHash":"A"}' | '/subjectVersion,/subjectHash'""",
            """'{"subjectVersion":"1","subjectHash":null}' | '/subjectVersion,/subjectHash'""",
            """'{"subjectVersion":1,"subjectHash":"{H}","decision":"APPROVE"}' | '/decision'""",
        ],
    )
    fun `script review request is checked before it is looked up`(body: String, paths: String) {
        val sent = body.replace("{H}", "0a".repeat(32))
        val contract = Contracts.violations(Contracts.openApiSchema("ScriptReviewRequest"), Contracts.json.readTree(sent))
        assertTrue(contract.isNotEmpty(), sent)
        fun send(revision: Any) = requestScriptReview(port, admin, revision, sent)
        assertError(400, "VALIDATION_FAILED", send(UUID.randomUUID()), *paths.split(",").toTypedArray())
        assertError(400, "VALIDATION_FAILED", send("1-1-1-1-1"), "revisionId")
    }

    /** `{H}` 는 올바른 해시다. 대본과 달리 회차는 1부터이고, 보지 않은 마지막 결정은 null 이나 생략으로 적는다. */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            """'{}' | '/decision,/subjectVersion,/subjectHash'""",
            """'{"decision":"HOLD","subjectVersion":0,"subjectHash":"A","lastDecisionId":"1"}' | '/decision,/subjectVersion,/subjectHash,/lastDecisionId'""",
            """'{"decision":"APPROVE","subjectVersion":1,"subjectHash":"{H}","lastDecisionId":1,"notes":" ","researchRevision":1}' | '/lastDecisionId,/notes,/researchRevision'""",
            """'{"decision":"APPROVE","subjectVersion":"1","subjectHash":"{H}","lastDecisionId":""}' | '/subjectVersion,/lastDecisionId'""",
        ],
    )
    fun `evidence decision is checked before it is looked up`(body: String, paths: String) {
        val sent = body.replace("{H}", "0a".repeat(32))
        val contract = Contracts.violations(Contracts.openApiSchema("EvidenceApprovalRequest"), Contracts.json.readTree(sent))
        assertTrue(contract.isNotEmpty(), sent)
        assertError(400, "VALIDATION_FAILED", decideEvidence(port, admin, UUID.randomUUID(), sent), *paths.split(",").toTypedArray())
    }

    /** 계약도 같은 본문을 거절한다. 조사한 적이 없는 주제의 0 은 받는다. */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            """'{}' | '/subjectVersion'""",
            """'{"subjectVersion":null}' | '/subjectVersion'""",
            """'{"subjectVersion":-1}' | '/subjectVersion'""",
            """'{"subjectVersion":"0"}' | '/subjectVersion'""",
            """'{"subjectVersion":0.5}' | '/subjectVersion'""",
            """'{"subjectVersion":2147483648}' | '/subjectVersion'""",
            """'{"subjectVersion":0,"topicId":"a"}' | '/topicId'""",
        ],
    )
    fun `a research request is checked before the topic is looked up`(body: String, paths: String) {
        val contract = Contracts.violations(Contracts.openApiSchema("ResearchJobCreate"), Contracts.json.readTree(body))
        assertTrue(contract.isNotEmpty(), body)
        assertError(400, "VALIDATION_FAILED", startResearch(body), *paths.split(",").toTypedArray())
        // H2 에는 테이블이 없어 형식을 지나면 500 이다
        assertError(500, "INTERNAL_ERROR", startResearch("""{"subjectVersion":0}"""))
    }

    @Test
    fun `claim links are checked before they are looked up`() {
        val id = "${UUID.randomUUID()}"
        fun put(entries: String, research: String = "1") = request(
            port, "PUT", "/api/v1/revisions/$id/claim-links", *admin.headers, "If-Match", "\"1\"",
            body = """{"researchRevision":$research,"entries":$entries}""",
        )
        listOf("null", "{}", "\"\"").forEach {
            assertError(400, "VALIDATION_FAILED", put(it, research = "0"), "/researchRevision", "/entries")
        }
        val wrong = mapOf(
            "1" to listOf(""),
            "{}" to listOf("/target", "/sceneSeq", "/noClaimReason"),
            """{"target":"TITLE","sceneSeq":1,"noClaimReason":"OPINION"}""" to listOf("/sceneSeq"),
            """{"target":"BODY","sceneSeq":61,"claimId":"A","claimVersion":0}""" to listOf("/target", "/sceneSeq", "/claimId", "/claimVersion"),
            """{"target":"CAPTION","claimId":"$id"}""" to listOf("/sceneSeq", "/claimVersion"),
            """{"target":"CAPTION","sceneSeq":1,"claimId":"$id","claimVersion":1,"noClaimReason":"OPINION"}""" to listOf("/noClaimReason"),
            """{"target":"CAPTION","sceneSeq":1,"noClaimReason":"FACT","note":"a"}""" to listOf("/noClaimReason", "/note"),
        )
        val paths = wrong.values.flatMapIndexed { index, names -> names.map { "/entries/$index$it" } }
        assertError(400, "VALIDATION_FAILED", put("${wrong.keys}"), *paths.toTypedArray())
        val title = """{"target":"TITLE","sceneSeq":null,"claimId":null,"claimVersion":null,"noClaimReason":"OPINION"}"""
        assertError(400, "VALIDATION_FAILED", put("${List(1211) { """{"target":"TITLE"}""" }}"), "/entries", *Array(99) { "/entries/$it/noClaimReason" })
        // H2 에는 테이블이 없어 형식을 지나면 500 이다
        assertError(500, "INTERNAL_ERROR", put("[$title]"))
    }

    /** 계약의 schema 로 적지 않은 글자다. 여기서 걸리지 않으면 DB 가 거절해 500 이 된다. */
    @Test
    fun `script notes hold only what can be stored`() {
        fun decide(notes: String, revision: Any = UUID.randomUUID()) = decideScript(
            port, admin, revision,
            Contracts.json.writeValueAsString(
                mapOf("decision" to "REJECT", "subjectVersion" to 1, "subjectHash" to "0a".repeat(32), "notes" to notes),
            ),
        )
        listOf("a\u0000", "a\tb", "가".repeat(2001)).forEach {
            assertError(400, "VALIDATION_FAILED", decide(it), "/notes")
        }
        // H2 에는 테이블이 없어 형식을 지나면 500 이다
        assertError(500, "INTERNAL_ERROR", decide("가\n".repeat(1000)))
        assertError(400, "VALIDATION_FAILED", decide("이유", revision = "1-1-1-1-1"), "revisionId")
        val list = get("/api/v1/revisions/1-1-1-1-1/script-approvals")
        assertError(400, "VALIDATION_FAILED", list, "revisionId")
    }

    /** 제목과 설명은 사람이 쓴 문구다. DB 가 거절할 값이 여기서 걸리지 않으면 500 이 된다. */
    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            """'{}' | '/title'""",
            """'{"title":null,"brief":null}' | '/title'""",
            """'{"title":"a","brief":1,"status":"HOLD"}' | '/brief,/status'""",
            """'{"title":"","brief":""}' | '/title,/brief'""",
            """'{"title":" ","brief":" \n "}' | '/title,/brief'""",
            """'{"title":"\u3000","brief":"\u00a0"}' | '/title,/brief'""",
            """'{"title":"a\u0000","brief":"a\u0000"}' | '/title,/brief'""",
            """'{"title":"\ud800","brief":"a\udc00"}' | '/title,/brief'""",
            """'{"title":"a\nb","brief":"a\r\nb"}' | '/title,/brief'""",
        ],
    )
    fun `topic text that cannot be stored is refused`(body: String, paths: String) =
        assertError(400, "VALIDATION_FAILED", postTopic(body), *paths.split(",").toTypedArray())

    @Test
    fun `topic text has a limit`() {
        val body = """{"title":"${"가".repeat(201)}","brief":"${"가".repeat(4001)}"}"""
        assertError(400, "VALIDATION_FAILED", postTopic(body), "/title", "/brief")
    }

    @ParameterizedTest
    @CsvSource(
        "state=, state",
        "state=draft, state",
        "state=DONE, state",
        "state=DRAFT&state=DRAFT, state",
        "limit=0, limit",
        "cursor=, cursor",
        "cursor=1, cursor",
        "cursor=1_1-1-1-1-1, cursor",
        "cursor=-1_00000000-0000-4000-8000-000000000001, cursor",
        "cursor=1234567890123456789_00000000-0000-4000-8000-000000000001, cursor",
        "cursor=1_------------------------------------, cursor",
    )
    fun `content list parameters are checked`(query: String, path: String) =
        assertError(400, "VALIDATION_FAILED", get("/api/v1/channels/${UUID.randomUUID()}/contents?$query"), path)

    @ParameterizedTest
    @CsvSource(
        "status=, status",
        "status=ready, status",
        "status=DONE, status",
        "status=READY&status=READY, status",
        "contentId=1, contentId",
        "contentId=, contentId",
        "topicId=1, topicId",
        "topicId=, topicId",
        "limit=0, limit",
        "cursor=1, cursor",
    )
    fun `job list parameters are checked`(query: String, path: String) =
        assertError(400, "VALIDATION_FAILED", get("/api/v1/channels/${UUID.randomUUID()}/jobs?$query"), path)

    @ParameterizedTest
    @CsvSource(
        "1-1-1-1-1, '', topicId",
        "00000000-0000-4000-8000-000000000001, limit=0, limit",
        "00000000-0000-4000-8000-000000000001, limit=101, limit",
        "00000000-0000-4000-8000-000000000001, cursor=1, cursor",
    )
    fun `research run list parameters are checked`(topic: String, query: String, path: String) =
        assertError(400, "VALIDATION_FAILED", get("/api/v1/topics/$topic/research-runs?$query"), path)

    /** EventSource 가 보내는 Accept 는 오류 본문의 형식을 바꾸지 않는다. */
    @Test
    fun `a malformed content is refused before the stream opens`() {
        val headers = arrayOf(*admin.headers, "Accept", "text/event-stream")
        val refused = request(port, "GET", "/api/v1/contents/1/events", *headers)
        assertError(400, "VALIDATION_FAILED", refused, "contentId")
    }

    @ParameterizedTest
    @CsvSource(
        "limit=0, limit",
        "limit=101, limit",
        "limit=ten, limit",
        "limit=, limit",
        "limit=1&limit=2, limit",
        "cursor=, cursor",
        "cursor=Not%20Valid, cursor",
    )
    fun `list parameters are checked`(query: String, path: String) =
        assertError(400, "VALIDATION_FAILED", request(port, "GET", "/api/v1/channels?$query", *admin.headers), path)

    @Test
    fun `undecodable query is a bad request`() {
        val response = sendHead(port, "GET /api/v1/channels?cursor=%zz HTTP/1.1", "Cookie: ${admin.cookie}")
        assertTrue(response.startsWith("HTTP/1.1 400 ") && "VALIDATION_FAILED" in response, response)
    }

    @Test
    fun `login body is checked before the password is compared`() {
        listOf(
            """{"loginId":"local-admin"}""" to arrayOf("/password"),
            """{"loginId":"no spaces","password":"x"}""" to arrayOf("/loginId"),
            // 한글은 한 글자가 3바이트다
            """{"loginId":"local-admin","password":"${"가".repeat(25)}"}""" to arrayOf("/password"),
            """{"loginId":"local-admin","password":"x","admin":true}""" to arrayOf("/admin"),
        ).forEach { (body, paths) ->
            assertError(400, "VALIDATION_FAILED", request(port, "POST", "/api/v1/auth/login", body = body), *paths)
        }
    }

    @Test
    fun `only an admin creates channels but the format is checked first`() {
        val member = store.addUser(passwords).openSession(port)
        assertError(403, "CHANNEL_ACCESS_DENIED", createChannel(port, member))
        assertError(400, "VALIDATION_FAILED", createChannel(port, member, slug = "Not Valid"), "/slug")
    }

    @Test
    fun `server errors hide the cause`() {
        // H2 에는 channels 테이블이 없다
        val query = request(port, "GET", "/api/v1/channels", *admin.headers)
        assertError(500, "INTERNAL_ERROR", query)
        assertFalse("channel_members" in query.body())

        store.unavailable = true
        val session = try {
            request(port, "GET", "/api/v1/channels", *admin.headers)
        } finally {
            store.unavailable = false
        }
        assertError(500, "INTERNAL_ERROR", session)
    }

    private fun get(path: String) = request(port, "GET", path, *admin.headers)

    private fun postJob(path: String, body: String) =
        request(port, "POST", "/api/v1/jobs/$path", *admin.headers, "Idempotency-Key", randomKey(), body = body)

    private fun startResearch(body: String, topic: Any = UUID.randomUUID()) = request(
        port, "POST", "/api/v1/topics/$topic/research-jobs", *admin.headers, "Idempotency-Key", randomKey(), body = body,
    )

    private fun postTopic(body: String) = request(
        port, "POST", "/api/v1/channels/${UUID.randomUUID()}/topics", *admin.headers,
        "Idempotency-Key", randomKey(), body = body,
    )

    private fun post(body: String) =
        request(port, "POST", "/api/v1/channels", *admin.headers, "Idempotency-Key", randomKey(), body = body)
}
