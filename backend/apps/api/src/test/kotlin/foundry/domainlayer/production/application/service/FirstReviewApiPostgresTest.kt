package foundry.domainlayer.production.application.service

import foundry.domainlayer.asset.application.port.out.AssetReferenceKind
import foundry.domainlayer.asset.application.service.AssetRetentionCheck
import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ProductionSettingsService
import foundry.domainlayer.channel.domain.model.VoiceSource
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.ContentState
import foundry.domainlayer.content.domain.model.RevisionSummary
import foundry.domainlayer.job.application.port.out.ProductionPauseStore
import foundry.domainlayer.job.domain.model.ProductionPause
import foundry.support.Contracts
import foundry.support.PostgresApiTest
import foundry.support.ReviewedProduction
import foundry.support.TestSession
import foundry.support.addChannel
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.apiPort
import foundry.support.assertError
import foundry.support.concurrently
import foundry.support.count
import foundry.support.decideEvidence
import foundry.support.editContent
import foundry.support.newContent
import foundry.support.newTopic
import foundry.support.randomKey
import foundry.support.request
import foundry.support.requestScriptReview
import foundry.support.sampleDraft
import foundry.support.setContentState
import foundry.support.startApi
import foundry.support.toBody
import foundry.support.whileFailing
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import java.net.http.HttpResponse
import java.util.UUID

/** P3-45: 1차 확인의 접수. 본 것과 다르면 아무것도 적지 않고, 몇 번을 눌러도 진행하는 합성은 하나다. */
@PostgresApiTest
class FirstReviewApiPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val settings: ProductionSettingsService,
    private val retention: AssetRetentionCheck,
    private val transactions: TransactionTemplate,
    private val passwords: PasswordHasher,
    private val pauses: ProductionPauseStore,
    beans: BeanFactory,
) {
    /** 확인한 뒤 접수하기 전에 생긴 변화. */
    enum class Change(val apply: FirstReviewApiPostgresTest.() -> Unit) {
        VIDEO({ mine.link(mine.scenes[0]) }),
        EVIDENCE({ mine.decideEvidence(ApprovalDecision.REJECT) }),
        TOPIC({ jdbc.sql("UPDATE topics SET title = '바뀐 주제' WHERE id = ?").param(mine.topic).update() }),
        SCRIPT({ mine.script.edit() }),
    }

    private val owner = jdbc.addUser(passwords)
    private val actor = Actor(owner.id, owner.loginId, admin = false)
    private val session = owner.openSession(port)
    private val channel = jdbc.addChannel().also { jdbc.addMember(it, owner, "OWNER") }
    private val mine = ReviewedProduction(beans, actor, channel)

    @Test
    fun `one click records the approvals and starts one render`() {
        val review = review()
        assertEquals(0, review["problems"].size())
        assertEquals("${mine.scriptApproval}", review["script"]["approvalId"].asString())
        // 화면이 보여 준 영상과 해시에 든 영상을 견줄 수 있다
        assertEquals(mine.clips.map { "$it" to true }, review["scenes"].values().map { it["assetId"].asString() to it["voiceChecked"].asBoolean() })
        assertEquals(true, review["topic"]["approvalId"].isNull && review["production"]["approvalId"].isNull)
        assertEquals(true to true, review["currentProduction"].isNull to review["acceptanceEnabled"].asBoolean())

        val accepted = accept()
        assertEquals(1 to "READY", accepted["productionNo"].asInt() to accepted["jobStatus"].asString())
        assertEquals(ContentState.RENDER_READY, state())
        val job = jdbc.sql("SELECT * FROM jobs WHERE id = ?::uuid").param(accepted["jobId"].asString()).query().singleRow()
        // 대상이 revision 이 아니면 수락할 때 승인을 확인하지 않는다
        assertEquals(
            listOf("RENDER_FINAL", mine.revision.id, mine.scriptApproval),
            listOf("type", "revision_id", "script_approval_id").map(job::get),
        )
        assertEquals(1, jdbc.count("outbox_events WHERE job_id = ? AND topic_suffix = 'job.render.v1'", job["id"]!!))
        assertEquals(1, jdbc.count("audit_log WHERE action = 'FIRST_REVIEW_APPROVED' AND entity_id = ?::uuid", accepted["productionId"].asString()))
        val approvals = jdbc.sql(
            "SELECT topic_approval_id, evidence_approval_id, script_approval_id, production_approval_id FROM productions WHERE id = ?::uuid",
        ).param(accepted["productionId"].asString()).query().singleRow().values.map { "$it" }
        val after = review()
        assertEquals(approvals, listOf("topic", "evidence", "script", "production").map { after[it]["approvalId"].asString() })
    }

    /** 승인이 묶는 글을 그대로 보여 준다. 설명은 없을 수 있다. */
    @Test
    fun `the reviewer sees the topic they approve`() {
        fun topic() = review()["topic"].let { Triple(it["title"].asString(), it["brief"].stringValue(null), it["subjectHash"].asString()) }
        fun save(brief: String?) =
            jdbc.sql("UPDATE topics SET title = '제목', brief = :brief WHERE id = :id").param("brief", brief).param("id", mine.topic).update()
        save("설명")
        val described = topic()
        assertEquals("제목" to "설명", described.first to described.second)
        save(null)
        assertEquals("제목" to null, topic().let { it.first to it.second })
        assertNotEquals(described.third, topic().third)
    }

    @Test
    fun `the review shows the production that was accepted`() {
        fun current() = review()["currentProduction"]
        fun JsonNode.flags() = this["valid"].asBoolean() to this["finished"].asBoolean()
        val first = accept()
        listOf("productionId", "productionNo", "jobId", "jobStatus").forEach { assertEquals(first[it], current()[it]) }
        assertEquals(true to false, current().flags())
        finish(first)
        assertEquals(true to true, current().flags())

        // 근거의 승인이 새 것으로 바뀌면 네 대상의 승인은 모두 유효해도 이 제작은 더 진행하지 않는다
        mine.decideEvidence(ApprovalDecision.REJECT)
        assertError(409, "APPROVAL_STALE", request(port, "GET", "$path/first-review", *session.headers))
        mine.decideEvidence(ApprovalDecision.APPROVE)
        val review = review()
        assertEquals(false to true, review["currentProduction"].flags())
        assertEquals(emptyList<String>(), listOf("topic", "evidence", "script", "production").filter { review[it]["approvalId"].isNull })

        val second = accept()
        assertEquals(second["jobId"] to (true to false), current().let { it["jobId"] to it.flags() })
        end(second, "FAILED")
        val third = accept()
        assertEquals(second["productionId"], third["productionId"])
        assertEquals(third["jobId"], current()["jobId"])
    }

    /** 같은 요청 키도, 새 키로 다시 누른 것도 같은 제작과 작업을 답한다. */
    @Test
    fun `clicking again changes nothing`() {
        val body = seen()
        val key = randomKey()
        val first = approve(body, key)
        assertEquals(first.body(), approve(body, key).body())
        assertError(409, "IDEMPOTENCY_CONFLICT", approve(body + ("revisionNo" to 9), key))
        assertEquals(first.accepted(), accept())
        assertStarted(productions = 1, jobs = 1)
        assertEquals(2, jdbc.count("approvals WHERE channel_id = ? AND kind IN ('TOPIC', 'PRODUCTION')", channel))
        assertEquals(1, jdbc.count("audit_log WHERE action = 'FIRST_REVIEW_APPROVED' AND channel_id = ?", channel))
    }

    @Test
    fun `simultaneous clicks start one render`() {
        val body = seen()
        val accepted = concurrently(6) { approve(body).accepted() }
        assertEquals(1, accepted.toSet().size)
        assertStarted(productions = 1, jobs = 1)
    }

    @ParameterizedTest
    @EnumSource(Change::class)
    fun `a change after the review records nothing`(change: Change) {
        val body = seen()
        change.apply(this)
        val before = state()
        val response = approve(body)
        // 새 대본은 아직 검수를 요청하지 않았다
        assertError(409, if (change == Change.SCRIPT) "CONTENT_STATE_CONFLICT" else "APPROVAL_STALE", response)
        assertEquals(before, state())
        assertStarted(productions = 0, jobs = 0)
    }

    @ParameterizedTest
    @ValueSource(
        strings = ["topicHash", "researchRevision", "evidenceHash", "revisionNo", "scriptHash", "productionHash", "productionSettingsVersion"],
    )
    fun `every value the person saw is compared`(field: String) {
        val body = seen()
        val other = if (body.getValue(field) is Int) 9 else "0".repeat(64)
        assertError(409, "APPROVAL_STALE", approve(body + (field to other)))
        assertError(400, "VALIDATION_FAILED", approve(body - field), "/$field")
        assertStarted(productions = 0, jobs = 0)
    }

    /** 검수를 기다리는 대본은 접수가 함께 승인한다. */
    @Test
    fun `a script waiting for review is approved together`() {
        val revision = waitForReview()
        val review = review()
        assertEquals(true, review["script"]["approvalId"].isNull)

        // 확인한 뒤 설정이 바뀌면 그 설정으로 승인하지 않는다
        val body = seen()
        settings.get(actor, channel).let { settings.save(actor, channel, it.version, it.values.copy(chosenVoiceSource = VoiceSource.SCENE_VIDEO, voiceId = "fake-ko"), "trace") }
        assertError(409, "APPROVAL_STALE", approve(body))
        assertStarted(productions = 0, jobs = 0)

        accept()
        assertEquals(ContentState.RENDER_READY, state())
        assertEquals(1, jdbc.count("approvals WHERE kind = 'SCRIPT' AND subject_id = ? AND decision = 'APPROVE'", revision.id))
        assertEquals(false, review()["script"]["approvalId"].isNull)
    }

    /** 고치지 않고 다시 요청하면 revision 과 해시가 같다. 반려하기 전에 화면을 연 사람의 접수는 본 결정이 달라 막힌다. */
    @Test
    fun `an acceptance that did not see the rejection records nothing`() {
        val revision = waitForReview()
        assertEquals(true, review()["lastScriptDecisionId"].isNull)
        val rejected = mine.script.decide(revision, ApprovalDecision.REJECT)
        jdbc.setContentState(mine.content, ContentState.AWAITING_SCRIPT_REVIEW)
        assertEquals("$rejected" to true, review().let { it["lastScriptDecisionId"].asString() to it["script"]["approvalId"].isNull })

        val key = randomKey()
        fun acceptAfter(last: Any?, key: String = randomKey()) = approve(seen() + ("lastScriptDecisionId" to last), key)
        listOf(null, "${UUID.randomUUID()}").forEach { assertError(409, "APPROVAL_STALE", acceptAfter(it, key)) }
        assertError(400, "VALIDATION_FAILED", acceptAfter("1-1-1-1-1"), "/lastScriptDecisionId")
        assertEquals(ContentState.AWAITING_SCRIPT_REVIEW, state())
        assertEquals(1, jdbc.count("approvals WHERE subject_id = ?", revision.id))
        assertStarted(productions = 0, jobs = 0)

        val accepted = acceptAfter("$rejected", key).accepted()
        assertEquals(ContentState.RENDER_READY, state())
        review().let { assertEquals(it["script"]["approvalId"], it["lastScriptDecisionId"]) }
        // 접수한 제작을 답할 때는 대본을 승인하지 않으므로 비교하지 않는다
        assertEquals(accepted, acceptAfter(null).accepted())
        assertStarted(productions = 1, jobs = 1)
    }

    /** 유효한 승인은 그대로 묶는다. 그사이 다른 사람이 승인했어도 덮을 결정이 없다. */
    @Test
    fun `an approved script is accepted whatever decision was seen`() {
        assertEquals(false, review()["script"]["approvalId"].isNull)
        approve(seen() + ("lastScriptDecisionId" to null)).accepted()
        assertStarted(productions = 1, jobs = 1)
    }

    /** 이 값을 모르는 화면의 접수는 전과 같다. */
    @Test
    fun `an acceptance that does not say what it saw is not compared`() {
        mine.script.decide(waitForReview(), ApprovalDecision.REJECT)
        jdbc.setContentState(mine.content, ContentState.AWAITING_SCRIPT_REVIEW)
        accept()
        assertStarted(productions = 1, jobs = 1)
    }

    /** P3-51. 상태를 SQL 로 바꾸지 않고, 손으로 쓴 대본이 검수 요청을 거쳐 합성까지 접수된다. */
    @Test
    fun `a written script reaches the render through the review request`() {
        val editor = jdbc.addUser(passwords).also { jdbc.addMember(channel, it, "EDITOR") }.openSession(port)
        val topic = newTopic(port, editor, channel)
        val content = newContent(port, editor, topic)
        val path = "/api/v1/contents/$content"
        editContent(port, editor, content, sampleDraft.toBody()).json(200, "Content")
        val script = request(port, "GET", "$path/revisions/1", *editor.headers).json(200, "Revision")
        script["scenes"].values().forEach { mine.link(UUID.fromString(it["sceneId"].asString())) }
        mine.research(1, topic)
        val research = request(port, "GET", "/api/v1/topics/$topic/research", *session.headers).json(200, "TopicResearch")
        val evidence = mapOf(
            "decision" to "APPROVE", "subjectVersion" to 1, "subjectHash" to research["research"]["evidenceSubjectHash"].asString(),
        )
        decideEvidence(port, session, topic, Contracts.json.writeValueAsString(evidence)).json(201, "Approval")
        assertError(409, "CONTENT_STATE_CONFLICT", request(port, "GET", "$path/first-review", *session.headers))

        val seen = mapOf("subjectVersion" to script["revisionNo"].asInt(), "subjectHash" to script["scriptSubjectHash"].asString())
        requestScriptReview(port, editor, script["revisionId"].asString(), Contracts.json.writeValueAsString(seen))
            .json(200, "RequestedScriptReview")
        assertEquals(0, review(path)["problems"].size())
        val accepted = approve(seen(path), path = path).accepted()
        assertEquals("READY", accepted["jobStatus"].asString())
        assertEquals("RENDER_READY", request(port, "GET", path, *session.headers).json(200, "Content")["state"].asString())
        assertStarted(productions = 1, jobs = 1)
    }

    /** 끝나지 못한 작업은 같은 제작의 다음 작업으로 잇는다. */
    @ParameterizedTest
    @CsvSource("CANCELLED, RENDERING", "FAILED, RENDERING", "BLOCKED, RENDER_READY")
    fun `a render that stopped starts again`(status: String, state: ContentState) {
        val first = accept()
        end(first, status)
        jdbc.setContentState(mine.content, state)
        val second = accept()
        assertEquals(first["productionId"], second["productionId"])
        assertNotEquals(first["jobId"], second["jobId"])
        assertEquals(ContentState.RENDER_READY, state())
        assertEquals(second, accept())
        assertStarted(productions = 1, jobs = 2)
        // 막힌 작업을 남겨 두면 나중에 다시 살아날 수 있다
        assertEquals(if (status == "BLOCKED") "CANCELLED" else status, status(first))
        assertEquals(1, jdbc.count("outbox_events WHERE job_id = ?::uuid AND topic_suffix = 'job.render.v1'", second["jobId"].asString()))
    }

    /** 영상을 바꿨다가 되돌려 승인은 다시 맞는다. 합성은 상태를 보고 멈추므로 새 작업이 필요하다. */
    @Test
    fun `a render left behind by a reverted change is replaced`() {
        val first = accept()
        jdbc.setContentState(mine.content, ContentState.ASSETS_PENDING)
        val second = accept()
        assertEquals(first["productionId"], second["productionId"])
        assertEquals("CANCELLED" to "READY", status(first) to status(second))
        assertEquals(ContentState.RENDER_READY, state())
        assertStarted(productions = 1, jobs = 2)
    }

    /** 앞 제작의 작업을 취소하고, 유효한 주제 승인은 다시 쓴다. */
    @Test
    fun `another video starts another production`() {
        val first = accept()
        mine.link(mine.scenes[0])
        jdbc.setContentState(mine.content, ContentState.ASSETS_PENDING)
        val second = accept()
        assertEquals(2, second["productionNo"].asInt())
        assertEquals("CANCELLED", status(first))
        assertEquals("READY", status(second))
        assertEquals(1, jdbc.count("approvals WHERE kind = 'TOPIC' AND subject_id = ?", mine.topic))
    }

    @Test
    fun `a finished production is returned until the content goes back`() {
        val first = accept()
        end(first, "SUCCEEDED")
        finish(first)
        jdbc.setContentState(mine.content, ContentState.REVIEW_REQUIRED)
        assertEquals(first["jobId"] to true, accept().let { it["jobId"] to it["finished"].asBoolean() })
        assertEquals(false, first["finished"].asBoolean())

        // 영상을 바꿨다가 되돌렸다. 앞 완성본을 검토하지 않고 다시 만든다
        jdbc.setContentState(mine.content, ContentState.ASSETS_PENDING)
        assertEquals(true, review()["currentProduction"].let { it["valid"].asBoolean() && it["finished"].asBoolean() })
        val second = accept()
        assertEquals(2, second["productionNo"].asInt())
        assertEquals(ContentState.RENDER_READY, state())
    }

    /** 완성본을 적고 작업을 끝내기 전에 worker 가 마지막 시도에서 죽었다. */
    @Test
    fun `a finished production is not made again even if its job failed`() {
        val first = accept()
        finish(first)
        end(first, "FAILED")
        jdbc.setContentState(mine.content, ContentState.REVIEW_REQUIRED)
        val again = accept()
        assertEquals("FAILED" to true, again["jobStatus"].asString() to again["finished"].asBoolean())
        assertStarted(productions = 1, jobs = 1)
        jdbc.sql("UPDATE contents SET archived_at = now() WHERE id = ?").param(mine.content).update()
        assertError(409, "CONTENT_STATE_CONFLICT", approve(seen()))
    }

    /** 연결은 장면보다 짧은 영상을 받지 않는다. 그 뒤에 파일이 달라져도 합성과 같은 계산으로 막는다. */
    @Test
    fun `a video shorter than its scene is refused before a job exists`() {
        jdbc.sql("UPDATE assets SET duration_ms = 1000 WHERE id = ?").param(mine.clips[1]).update()
        assertEquals(listOf(2), review()["problems"].values().map { it["sceneNo"].asInt() })
        assertError(422, "UNPROCESSABLE_REQUEST", approve(seen()), "/scenes/2")
        assertStarted(productions = 0, jobs = 0)
    }

    @Test
    fun `a topic on hold is refused as a whole`() {
        jdbc.sql("UPDATE topics SET status = 'HOLD' WHERE id = ?").param(mine.topic).update()
        assertEquals(true, review()["problems"].single()["sceneNo"].isNull)
        assertError(422, "UNPROCESSABLE_REQUEST", approve(seen()), "contentId")
        assertStarted(productions = 0, jobs = 0)
    }

    @Test
    fun `scenes that cannot be composed are named`() {
        mine.link(mine.scenes[1], voiceChecked = false)
        assertEquals(listOf(2), review()["problems"].values().map { it["sceneNo"].asInt() })
        assertError(422, "UNPROCESSABLE_REQUEST", approve(seen()), "/scenes/2")
        assertStarted(productions = 0, jobs = 0)
    }

    @ParameterizedTest
    @EnumSource(ContentState::class, names = ["SCRIPT_READY", "APPROVED", "PUBLISHED"])
    fun `content outside this step is refused`(state: ContentState) {
        val body = seen()
        jdbc.setContentState(mine.content, state)
        assertError(409, "CONTENT_STATE_CONFLICT", request(port, "GET", "$path/first-review", *session.headers))
        assertError(409, "CONTENT_STATE_CONFLICT", approve(body))
        assertStarted(productions = 0, jobs = 0)
    }

    @Test
    fun `only members see it and only approvers accept it`() {
        val body = seen()
        val stranger = jdbc.addUser(passwords).openSession(port)
        assertError(404, "RESOURCE_NOT_FOUND", request(port, "GET", "$path/first-review", *stranger.headers))
        assertError(404, "RESOURCE_NOT_FOUND", approve(body, session = stranger))
        fun member(role: String) = jdbc.addUser(passwords).also { jdbc.addMember(channel, it, role) }.openSession(port)
        listOf("VIEWER", "EDITOR").map(::member).forEach {
            assertEquals(200, request(port, "GET", "$path/first-review", *it.headers).statusCode())
            assertError(403, "CHANNEL_ACCESS_DENIED", approve(body, session = it))
        }
        assertStarted(productions = 0, jobs = 0)
        approve(body, session = member("REVIEWER")).accepted()
    }

    @Test
    fun `a paused channel starts nothing`() {
        val body = seen()
        val key = randomKey()
        pauses.change(ProductionPause.Channel(channel), true)
        assertError(409, "JOB_STATE_CONFLICT", approve(body, key))
        assertStarted(productions = 0, jobs = 0)
        pauses.change(ProductionPause.Channel(channel), false)
        approve(body, key).accepted()
    }

    /** 합성할 worker 가 없는 환경의 값이다. 비어 있어도 기동하고 조회는 된다. */
    @ParameterizedTest
    @ValueSource(strings = ["", "false"])
    fun `nothing piles up until the environment accepts productions`(value: String) = startApi("FIRST_REVIEW_ACCEPT=$value") { api ->
        val before = state()
        val body = Contracts.json.writeValueAsString(seen())
        val review = request(api.apiPort, "GET", "$path/first-review", *session.headers).json(200, "FirstReview")
        assertEquals(false, review["acceptanceEnabled"].asBoolean())
        val response = request(
            api.apiPort, "POST", "$path/first-approvals", *session.headers, "Idempotency-Key", randomKey(), body = body,
        )
        assertError(409, "JOB_STATE_CONFLICT", response)
        assertEquals(before, state())
        assertStarted(productions = 0, jobs = 0)
    }

    @Test
    fun `an archived content starts nothing`() {
        val body = seen()
        jdbc.sql("UPDATE contents SET archived_at = now() WHERE id = ?").param(mine.content).update()
        assertError(409, "CONTENT_STATE_CONFLICT", approve(body))
        assertStarted(productions = 0, jobs = 0)
    }

    /** 네 승인, 제작, 작업, 명령, 감사 가운데 하나라도 적지 못하면 모두 없던 일이다. */
    @ParameterizedTest
    @ValueSource(strings = ["approvals", "productions", "jobs", "outbox_events", "audit_log"])
    fun `a failed write leaves nothing and the key can be reused`(table: String) {
        val body = seen()
        val key = randomKey()
        val before = state()
        jdbc.whileFailing("INSERT", table, "NEW.channel_id = '$channel'") {
            assertError(500, "INTERNAL_ERROR", approve(body, key))
        }
        assertStarted(productions = 0, jobs = 0)
        assertEquals(before, state())
        assertEquals(0, jdbc.count("approvals WHERE channel_id = ? AND kind IN ('TOPIC', 'PRODUCTION')", channel))
        approve(body, key).accepted()
    }

    /** V38 의 삭제가 쓰는 확인이다. 접수한 순간부터 넣을 영상을 지울 수 없다. */
    @Test
    fun `the videos of an accepted production cannot be deleted`() {
        accept()
        // 장면과의 연결이 풀려도 남는 이유다
        val used = mine.clips.first()
        mine.link(mine.scenes[0])
        val usage = checkNotNull(transactions.execute { retention.recheck(actor, channel, used) })
        assertEquals(false, usage.eligibleForDeletion)
        assertEquals(true, AssetReferenceKind.ACTIVE_RENDER in usage.references.map { it.kind })
    }

    private val path = "/api/v1/contents/${mine.content}"

    private fun review(path: String = this.path): JsonNode = request(port, "GET", "$path/first-review", *session.headers).json(200, "FirstReview")

    /** 새 대본을 써서 장면마다 영상을 연결하고 검수를 기다리게 한다. */
    private fun waitForReview(): RevisionSummary = mine.script.edit().also { revision ->
        jdbc.sql("SELECT id FROM scenes WHERE revision_id = ?").param(revision.id).query(UUID::class.java).list()
            .forEach { mine.link(checkNotNull(it)) }
        jdbc.setContentState(mine.content, ContentState.AWAITING_SCRIPT_REVIEW)
    }

    /** 지금 화면이 보내는 값. */
    private fun seen(path: String = this.path): Map<String, Any> = review(path).let {
        assertEquals(VoiceSource.SCENE_VIDEO.name, it["voiceSource"].asString())
        mapOf(
            "topicHash" to it["topic"]["subjectHash"].asString(),
            "researchRevision" to it["evidence"]["subjectVersion"].asInt(),
            "evidenceHash" to it["evidence"]["subjectHash"].asString(),
            "revisionNo" to it["script"]["subjectVersion"].asInt(),
            "scriptHash" to it["script"]["subjectHash"].asString(),
            "productionHash" to it["production"]["subjectHash"].asString(),
            "productionSettingsVersion" to it["productionSettingsVersion"].asInt(),
        )
    }

    private fun approve(
        body: Map<String, Any?>, key: String = randomKey(), session: TestSession = this.session, path: String = this.path,
    ) = request(
        port, "POST", "$path/first-approvals", *session.headers, "Idempotency-Key", key, body = Contracts.json.writeValueAsString(body),
    )

    /** 보고 바로 접수한다. */
    private fun accept(): JsonNode = approve(seen()).accepted()

    private fun HttpResponse<String>.accepted() = json(202, "AcceptedProduction")

    private fun HttpResponse<String>.json(status: Int, schema: String): JsonNode {
        assertEquals(status, statusCode(), body())
        return Contracts.json.readTree(body())
            .also { assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema(schema), it)) }
    }

    private fun end(accepted: JsonNode, status: String) =
        jdbc.sql("UPDATE jobs SET status = ? WHERE id = ?::uuid").params(status, accepted["jobId"].asString()).update()

    private fun status(accepted: JsonNode): String =
        jdbc.sql("SELECT status FROM jobs WHERE id = ?::uuid").param(accepted["jobId"].asString()).query(String::class.java).single()

    /** 합성 작업이 완성본을 적은 것처럼 만든다. */
    private fun finish(accepted: JsonNode) {
        val asset = UUID.randomUUID()
        jdbc.sql(
            """
            INSERT INTO assets (id, channel_id, kind, media_type, object_key, sha256, size_bytes, duration_ms, source_mode,
                                rights_status, status, ready_at, expires_at)
            VALUES (:id, :channel, 'VIDEO', 'video/mp4', 'channels/' || :channel || '/assets/' || :id || '/original.mp4',
                    repeat('a', 64), 1, 16000, 'LOCAL', 'REVIEW_REQUIRED', 'READY', now(), now() + interval '1 day')
            """,
        ).param("id", asset).param("channel", channel).update()
        jdbc.sql(
            """
            INSERT INTO renders (id, channel_id, production_id, job_id, asset_id, timeline_sha256, check_record)
            VALUES (:id, :channel, :production::uuid, :job::uuid, :id, repeat('a', 64), '{}')
            """,
        ).param("id", asset).param("channel", channel).param("production", accepted["productionId"].asString())
            .param("job", accepted["jobId"].asString()).update()
    }

    private fun state() = ContentState.valueOf(
        jdbc.sql("SELECT state FROM contents WHERE id = ?").param(mine.content).query(String::class.java).single(),
    )

    private fun assertStarted(productions: Int, jobs: Int) {
        assertEquals(productions, jdbc.count("productions WHERE channel_id = ?", channel))
        assertEquals(jobs, jdbc.count("jobs WHERE channel_id = ?", channel))
    }
}
