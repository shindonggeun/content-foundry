package foundry.domainlayer.content.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.ClaimEntry
import foundry.domainlayer.content.domain.model.ClaimPlace
import foundry.domainlayer.content.domain.model.ClaimTarget
import foundry.domainlayer.content.domain.model.ContentState
import foundry.domainlayer.content.domain.model.ContentState.AWAITING_SCRIPT_REVIEW
import foundry.domainlayer.content.domain.model.RevisionDraft
import foundry.support.Contracts
import foundry.support.PostgresApiTest
import foundry.support.ReviewedScript
import foundry.support.TestPostgres
import foundry.support.TestSession
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.blocksAnother
import foundry.support.count
import foundry.support.decideScript
import foundry.support.editContent
import foundry.support.errorWithoutTraceId
import foundry.support.json
import foundry.support.newChannel
import foundry.support.newContent
import foundry.support.newTopic
import foundry.support.randomKey
import foundry.support.request
import foundry.support.requestScriptReview
import foundry.support.sampleDraft
import foundry.support.setContentState
import foundry.support.toBody
import foundry.support.whileFailing
import foundry.support.whileLocked
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

private const val REQUESTED = "SCRIPT_REVIEW_REQUESTED"
private const val CREATED = "CONTENT_REVISION_CREATED"

/** P3-51: 대본 검수의 요청. 콘텐츠를 검수 대기로 한 번만 옮기고 승인은 만들지 않는다. */
@PostgresApiTest
class ScriptReviewRequestPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val beans: BeanFactory,
) {
    /** 요청하는 사람이 본 대본. */
    private class Seen(val id: UUID, private val no: Int, private val hash: String) {
        fun fields(vararg changes: Pair<String, Any?>): Map<String, Any?> = mapOf("subjectVersion" to no, "subjectHash" to hash) + changes
    }

    private val owner = jdbc.addUser(passwords, admin = true)
    private val session = owner.openSession(port)
    private val channel = newChannel(port, session)
    private val content = newContent(port, session, newTopic(port, session, channel))
    private val revision = edit(sampleDraft, version = 1)

    @ParameterizedTest
    @EnumSource(ContentState::class, names = ["DRAFT", "RESEARCH_READY", "CLAIMS_VERIFIED", "SCRIPT_READY"])
    fun `a request moves the script to its review`(from: ContentState) {
        // 손으로 쓴 대본은 DRAFT 에 있다. 나머지로 옮기는 기능은 아직 없거나 아래 시험이 거친다
        assertContent("DRAFT", version = 2)
        if (from != ContentState.DRAFT) jdbc.setContentState(content, from)
        val answer = ask().json("RequestedScriptReview")
        assertEquals(listOf("$content", "${revision.id}", "AWAITING_SCRIPT_REVIEW", "3"), answer.values().map { it.asString() })
        assertContent("AWAITING_SCRIPT_REVIEW", version = 3)
        assertEquals(0, jdbc.count("approvals WHERE channel_id = ?", channel))
        assertEquals(listOf("CONTENT_CREATED" to null, CREATED to 1, REQUESTED to 1), history())
        val audit = "audit_log WHERE action = ? AND entity_type = 'CONTENT_REVISION' AND entity_id = ? AND actor_id = ? AND channel_id = ?"
        assertEquals(1, jdbc.count(audit, REQUESTED, revision.id, owner.id, channel))
    }

    /** 상태를 직접 바꾸지 않고, 반려한 대본과 승인한 뒤 고친 대본이 다시 검수까지 간다. */
    @Test
    fun `a script that came back is requested again`() {
        ask().json("RequestedScriptReview")
        decide(revision, "REJECT").json("Approval", 201)
        assertContent("SCRIPT_READY", version = 4)
        // 고치지 않아도 다시 요청할 수 있다
        assertEquals(5, ask().json("RequestedScriptReview")["version"].asInt())
        decide(revision, "REJECT").json("Approval", 201)
        val second = edit(sampleDraft.copy(title = "반려한 뒤 고친 제목"), version = 6)
        assertContent("SCRIPT_READY", version = 7)
        ask(second).json("RequestedScriptReview")
        decide(second, "APPROVE").json("Approval", 201)
        assertContent("ASSETS_PENDING", version = 9)
        assertError(409, "CONTENT_STATE_CONFLICT", ask(second))
        val third = edit(sampleDraft.copy(title = "승인한 뒤 고친 제목"), version = 9)
        assertContent("SCRIPT_READY", version = 10)
        ask(third).json("RequestedScriptReview")
        assertContent("AWAITING_SCRIPT_REVIEW", version = 11)
        assertEquals(4, requests())
    }

    /** 고치지 않고 다시 요청하면 revision 과 해시가 같다. 반려하기 전에 화면을 연 검수자의 승인은 본 결정이 달라 막힌다. */
    @Test
    fun `an approval that did not see the rejection is refused`() {
        ask().json("RequestedScriptReview")
        val opened = lastDecision()
        assertNull(opened)
        decide(revision, "REJECT", session = member("REVIEWER")).json("Approval", 201)
        ask(session = member("EDITOR")).json("RequestedScriptReview")
        val before = row()
        val key = randomKey()
        assertError(409, "APPROVAL_STALE", decide(revision, "APPROVE", "lastDecisionId" to opened, key = key))
        assertEquals(before, row())
        assertEquals(1, jdbc.count("approvals WHERE channel_id = ?", channel))
        assertEquals(1, jdbc.count("idempotent_requests WHERE channel_id = ? AND operation = 'approveScript'", channel))
        assertEquals(listOf(REQUESTED, "SCRIPT_REJECTED", REQUESTED), history().map { it.first }.takeLast(3))
        decide(revision, "APPROVE", "lastDecisionId" to lastDecision(), key = key).json("Approval", 201)
        assertContent("ASSETS_PENDING", version = 6)
    }

    /** 셋 다 잠금을 기다리게 한 뒤 풀어 준다. 승인은 앞의 반려와 요청이 끝난 뒤의 마지막 결정과 견준다. */
    @Test
    fun `a rejection finished while the approval waited is not overwritten`() {
        ask().json("RequestedScriptReview")
        val sends = listOf(
            { decide(revision, "REJECT") }, { ask() }, { decide(revision, "APPROVE", "lastDecisionId" to null) },
        )
        val (rejected, requested, approved) = jdbc.whileLocked(content) { waiting ->
            sends.mapIndexed { index, send -> CompletableFuture.supplyAsync(send).also { waiting(index + 1) } }
        }.map { it.get(20, TimeUnit.SECONDS) }
        rejected.json("Approval", 201)
        requested.json("RequestedScriptReview")
        assertError(409, "APPROVAL_STALE", approved)
        assertEquals(1, jdbc.count("approvals WHERE channel_id = ?", channel))
        assertContent("AWAITING_SCRIPT_REVIEW", version = 5)
    }

    /** 주장 연결이 없는 대본은 승인도 근거를 보지 않는다. 사람이 읽고 정하고, 제작은 1차 확인이 막는다. ADR-091. */
    @Test
    fun `a script without research is approved but not produced`() {
        ask().json("RequestedScriptReview")
        decide(revision, "APPROVE").json("Approval", 201)
        assertContent("ASSETS_PENDING", version = 4)
        assertError(409, "APPROVAL_STALE", request(port, "GET", "/api/v1/contents/$content/first-review", *session.headers))
    }

    @Test
    fun `asking again writes nothing`() {
        val key = randomKey()
        val first = ask(key = key)
        first.json("RequestedScriptReview")
        val before = row()
        assertEquals(first.body(), ask(key = key).body())
        assertEquals(first.body(), ask().body())
        assertEquals(before, row())
        assertEquals(1, requests())
        assertError(409, "IDEMPOTENCY_CONFLICT", ask(fields = revision.fields("subjectVersion" to 2), key = key))
        // 같은 요청은 그 뒤 상태가 바뀌어도 처음의 답을 받는다
        decide(revision, "APPROVE").json("Approval", 201)
        assertEquals(first.body(), ask(key = key).json("RequestedScriptReview").toString())
        assertContent("ASSETS_PENDING", version = 4)
        assertEquals(1, requests())
    }

    /** 둘 다 잠금을 기다리게 한 뒤 풀어 준다. 새 키면 콘텐츠를, 같은 키면 앞 요청을 기다린다. */
    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `requests at once move the content once`(sameKey: Boolean) {
        val key = randomKey()
        val answers = jdbc.whileLocked(content) { waiting ->
            List(2) { index -> CompletableFuture.supplyAsync { ask(key = if (sameKey) key else randomKey()) }.also { waiting(index + 1) } }
        }.map { it.get(20, TimeUnit.SECONDS).json("RequestedScriptReview") }
        assertEquals(1, answers.toSet().size)
        assertContent("AWAITING_SCRIPT_REVIEW", version = 3)
        assertEquals(1, requests())
    }

    @Test
    fun `a request for another script is stale`() {
        listOf("subjectVersion" to 0, "subjectVersion" to 2, "subjectHash" to "0".repeat(64)).forEach {
            assertError(409, "APPROVAL_STALE", ask(fields = revision.fields(it)))
        }
        assertNotRequested(version = 2)
        // 잠금을 기다리는 사이 새 대본이 저장됐다
        val changed = sampleDraft.copy(title = "다른 제목")
        val (edited, late) = jdbc.whileLocked(content) { waiting ->
            listOf({ editContent(port, session, content, changed.toBody(), "\"2\"") }, { ask() }).mapIndexed { index, send ->
                CompletableFuture.supplyAsync(send).also { waiting(index + 1) }
            }
        }.map { it.get(20, TimeUnit.SECONDS) }
        edited.json("Content")
        assertError(409, "APPROVAL_STALE", late)
        val current = read(2)
        assertError(409, "APPROVAL_STALE", ask(fields = current.fields()))
        assertNotRequested(version = 3)

        // 본 대본이 다르면 상태보다 먼저 알린다
        jdbc.setContentState(content, ContentState.PUBLISHED)
        assertError(409, "APPROVAL_STALE", ask())
        jdbc.setContentState(content, AWAITING_SCRIPT_REVIEW)
        assertError(409, "APPROVAL_STALE", ask())
    }

    /** 검수를 지난 대본은 대본 결정 API 가 다시 받는다. */
    @Test
    fun `a script past its review or finished is refused`() {
        val before = setOf("DRAFT", "RESEARCH_READY", "CLAIMS_VERIFIED", "SCRIPT_READY", "AWAITING_SCRIPT_REVIEW")
        ContentState.entries.filter { it.name !in before }.forEach { state ->
            jdbc.setContentState(content, state)
            val refused = ask()
            assertError(409, "CONTENT_STATE_CONFLICT", refused)
            assertTrue(state.name in refused.body(), refused.body())
            assertContent(state.name, version = 2)
        }
        assertEquals(0, requests())
    }

    /** 상태만 바꿀 때는 DB 의 트리거가 보관을 막지 않는다. 이미 검수를 기다려 쓸 것이 없어도 거절한다. */
    @ParameterizedTest
    @CsvSource("content, DRAFT", "content, AWAITING_SCRIPT_REVIEW", "channel, DRAFT", "channel, AWAITING_SCRIPT_REVIEW")
    fun `an archived target is refused until it is restored`(target: String, state: ContentState) {
        jdbc.setContentState(content, state)
        val archive = if (target == "content") "/api/v1/contents/$content/archive" else "/api/v1/channels/$channel/archive"
        assertEquals(204, request(port, "PUT", archive, *session.headers).statusCode())
        val before = row()
        val key = randomKey()
        assertError(409, "CONTENT_STATE_CONFLICT", ask(key = key))
        assertEquals(before, row())
        assertEquals(0, requests())
        // 거절한 요청은 멱등 기록이 없어 같은 키로 다시 보낼 수 있다
        assertEquals(204, request(port, "DELETE", archive, *session.headers).statusCode())
        ask(key = key).json("RequestedScriptReview")
        assertEquals(if (state == AWAITING_SCRIPT_REVIEW) 0 else 1, requests())
    }

    @Test
    fun `editors request and others do not`() {
        assertError(403, "CHANNEL_ACCESS_DENIED", ask(session = member("VIEWER")))
        val stranger = jdbc.addUser(passwords, admin = true).openSession(port)
        val hidden = listOf(ask(session = stranger), ask(session = stranger, id = UUID.randomUUID()))
        hidden.forEach { assertError(404, "RESOURCE_NOT_FOUND", it) }
        assertEquals(1, hidden.map(::errorWithoutTraceId).toSet().size)
        // 보지 못하는 대본이나 고칠 수 없는 대본이면 본 값이 맞는지도 알리지 않는다
        val wrong = revision.fields("subjectHash" to "0".repeat(64))
        assertError(403, "CHANNEL_ACCESS_DENIED", ask(fields = wrong, session = member("VIEWER")))
        assertError(404, "RESOURCE_NOT_FOUND", ask(fields = wrong, session = stranger))
        fun send(vararg headers: String) = request(
            port, "POST", "/api/v1/revisions/${revision.id}/script-review-requests", *headers, "Idempotency-Key", randomKey(),
            body = Contracts.json.writeValueAsString(revision.fields()),
        )
        assertEquals(401, send("X-CSRF-Token", session.csrfToken).statusCode())
        assertError(403, "CSRF_TOKEN_INVALID", send("Cookie", session.cookie))
        assertNotRequested(version = 2)
        ask(session = member("EDITOR")).json("RequestedScriptReview")
    }

    @ParameterizedTest
    @CsvSource("VIEWER, 403, CHANNEL_ACCESS_DENIED", ", 404, RESOURCE_NOT_FOUND")
    fun `a role lost while waiting requests nothing`(role: String?, status: Int, code: String) {
        val account = jdbc.addUser(passwords).also { jdbc.addMember(channel, it, "EDITOR") }
        val editor = account.openSession(port)
        val refused = jdbc.whileLocked(content) { waiting ->
            CompletableFuture.supplyAsync { ask(session = editor) }.also {
                waiting(1)
                jdbc.sql("DELETE FROM channel_members WHERE channel_id = ? AND user_id = ?").params(channel, account.id).update()
                if (role != null) jdbc.addMember(channel, account, role)
            }
        }.get(20, TimeUnit.SECONDS)
        assertError(status, code, refused)
        assertNotRequested(version = 2)
    }

    @ParameterizedTest
    @ValueSource(strings = ["contents", "audit_log"])
    fun `a failed write leaves nothing and the key can be reused`(table: String) {
        val key = randomKey()
        jdbc.whileFailing(if (table == "contents") "UPDATE" else "INSERT", table, "NEW.channel_id = '$channel'") {
            assertError(500, "INTERNAL_ERROR", ask(key = key))
        }
        assertNotRequested(version = 2)
        ask(key = key).json("RequestedScriptReview")
        assertContent("AWAITING_SCRIPT_REVIEW", version = 3)
    }

    /** 유효한 근거 승인이 없어도 요청은 받는다. 본 뒤에 근거 승인이 바뀌면 다시 읽게 한다. */
    @Test
    fun `evidence decided after the script was read makes the request stale`() {
        val script = ReviewedScript(beans, Actor(owner.id, owner.loginId, admin = false), channel)
        val claim = script.research(1).first()
        script.edit()
        val linked = script.link(ClaimEntry(ClaimPlace(ClaimTarget.TITLE), claim))
        val unapproved = read(1, script.content)
        script.decideEvidence()
        assertError(409, "APPROVAL_STALE", ask(unapproved))
        val approved = read(1, script.content)
        assertNotEquals(unapproved.fields(), approved.fields())
        script.decideEvidence(ApprovalDecision.REJECT)
        assertError(409, "APPROVAL_STALE", ask(approved))
        assertEquals(0, jdbc.count("audit_log WHERE action = ? AND entity_id = ?", REQUESTED, linked.id))
        ask(read(1, script.content)).json("RequestedScriptReview")
        assertEquals(1, jdbc.count("audit_log WHERE action = ? AND entity_id = ?", REQUESTED, linked.id))
    }

    /** 제작 기록은 시각으로 쪽을 나눈다. 오래 기다린 요청이 먼저 끝난 반려의 앞에 끼면 이미 읽은 사람은 보지 못한다. */
    @Test
    fun `a request that waited is recorded after what it waited for`() {
        ask().json("RequestedScriptReview")
        val key = randomKey()
        val late = TestPostgres.connect().use { holder ->
            holder.autoCommit = false
            // 같은 키의 앞 요청이 끝나기를 기다린다. 트랜잭션은 이미 시작했다
            holder.createStatement().execute(
                "INSERT INTO idempotent_requests (id, actor_id, channel_id, operation, idempotency_key, request_hash) VALUES " +
                    "(gen_random_uuid(), '${owner.id}', '$channel', 'requestScriptReview', '$key', repeat('0', 64))",
            )
            val waiting = CompletableFuture.supplyAsync { ask(key = key) }
            await().atMost(Duration.ofSeconds(10)).until { holder.blocksAnother() }
            decide(revision, "REJECT").json("Approval", 201)
            holder.rollback()
            waiting.get(20, TimeUnit.SECONDS)
        }
        assertEquals(5, late.json("RequestedScriptReview")["version"].asInt())
        assertEquals(listOf(REQUESTED, "SCRIPT_REJECTED", REQUESTED), history().map { it.first }.takeLast(3))
    }

    private fun ask(
        seen: Seen = revision,
        fields: Map<String, Any?> = seen.fields(),
        session: TestSession = this.session,
        key: String = randomKey(),
        id: UUID = seen.id,
    ): HttpResponse<String> = requestScriptReview(port, session, id, Contracts.json.writeValueAsString(fields), key)

    private fun decide(
        seen: Seen, decision: String, vararg more: Pair<String, Any?>, session: TestSession = this.session, key: String = randomKey(),
    ): HttpResponse<String> =
        decideScript(port, session, seen.id, Contracts.json.writeValueAsString(seen.fields("decision" to decision, *more)), key)

    /** 화면이 `lastDecisionId` 로 돌려보낼 값. */
    private fun lastDecision(): String? =
        request(port, "GET", "/api/v1/revisions/${revision.id}/script-approvals", *session.headers).json("ScriptApprovalHistory")["items"]
            .values().firstOrNull()?.get("approvalId")?.asString()

    private fun edit(draft: RevisionDraft, version: Int): Seen {
        val saved = editContent(port, session, content, draft.toBody(), "\"$version\"").json("Content")
        return read(saved.at("/currentRevision/revisionNo").asInt())
    }

    private fun read(no: Int, content: UUID = this.content): Seen {
        val read = request(port, "GET", "/api/v1/contents/$content/revisions/$no", *session.headers).json("Revision")
        return Seen(UUID.fromString(read["revisionId"].asString()), no, read["scriptSubjectHash"].asString())
    }

    private fun member(role: String): TestSession =
        jdbc.addUser(passwords).also { jdbc.addMember(channel, it, role) }.openSession(port)

    private fun history(): List<Pair<String, Int?>> =
        request(port, "GET", "/api/v1/contents/$content/history", *session.headers).json("ContentHistoryPage")["items"].values()
            .map { item -> item["type"].asString() to item["revisionNo"].takeUnless { it.isNull }?.asInt() }

    private fun requests() = jdbc.count("audit_log WHERE channel_id = ? AND action = ?", channel, REQUESTED)

    /** 고친 시각까지 콘텐츠의 모든 값. */
    private fun row(): Map<String, Any?> = jdbc.sql("SELECT * FROM contents WHERE id = ?").param(content).query().singleRow()

    private fun assertContent(state: String, version: Int) {
        val stored = request(port, "GET", "/api/v1/contents/$content", *session.headers).json("Content")
        assertEquals(state to version, stored["state"].asString() to stored["version"].asInt())
    }

    /** 거절한 요청은 상태도 감사도 멱등 기록도 남기지 않는다. */
    private fun assertNotRequested(version: Int) {
        assertContent("DRAFT", version)
        assertEquals(0, requests())
        assertEquals(0, jdbc.count("idempotent_requests WHERE channel_id = ? AND operation = 'requestScriptReview'", channel))
    }
}
