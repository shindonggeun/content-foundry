package foundry.domainlayer.publishing.application.service

import foundry.domainlayer.asset.domain.model.RightsStatus
import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.ContentState
import foundry.domainlayer.content.domain.model.ContentStateConflictException
import foundry.global.error.ResourceNotFoundException
import foundry.support.Contracts
import foundry.support.FinalVideoScreen
import foundry.support.PostgresApiTest
import foundry.support.ReviewedProduction
import foundry.support.SeenVideo
import foundry.support.TestSession
import foundry.support.addChannel
import foundry.support.addMember
import foundry.support.addRender
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.channelRows
import foundry.support.concurrently
import foundry.support.count
import foundry.support.editContent
import foundry.support.json
import foundry.support.randomKey
import foundry.support.renderRecord
import foundry.support.request
import foundry.support.sampleDraft
import foundry.support.setContentState
import foundry.support.setRights
import foundry.support.toBody
import foundry.support.whileFailing
import foundry.support.whileLocked
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.IllegalTransactionStateException
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import java.net.http.HttpResponse
import java.util.UUID
import java.util.concurrent.CompletableFuture

/** P3-56: 2차 확인의 접수. 본 완성본에만 결정하고, 결정과 상태는 함께 남거나 함께 남지 않는다. */
@PostgresApiTest
class FinalVideoDecisionPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val videos: FinalVideos,
    private val transactions: TransactionTemplate,
    beans: BeanFactory,
) {
    /** 확인한 뒤 접수하기 전이나 승인한 뒤에 생긴 변화. 콘텐츠의 상태는 그대로다. */
    enum class Change(val apply: FinalVideoDecisionPostgresTest.() -> Unit) {
        CLIP({ mine.link(mine.scenes[0]).also { jdbc.setRights(it, "CLEARED") } }),
        EVIDENCE({ mine.decideEvidence(ApprovalDecision.REJECT) }),
        TOPIC({ jdbc.sql("UPDATE topics SET title = '바뀐 주제' WHERE id = ?").param(mine.topic).update() }),
        SCRIPT_REAPPROVED({ mine.script.decide(mine.revision) }),
        SCRIPT_REJECTED({ mine.script.decide(mine.revision, ApprovalDecision.REJECT) }),
        SCRIPT_EDITED({ assertEquals(200, editContent(port, session, mine.content, sampleDraft.toBody(), "\"${version()}\"").statusCode()) }),
        NEW_PRODUCTION({ mine.start() }),
        NEW_VIDEO({ screen.finish() }),
    }

    private val owner = jdbc.addUser(passwords)
    private val session = owner.openSession(port)
    private val channel = jdbc.addChannel().also { jdbc.addMember(it, owner, "OWNER") }
    private val mine = ReviewedProduction(beans, Actor(owner.id, owner.loginId, admin = false), channel)
    private val screen = FinalVideoScreen(port, jdbc, mine, session)
    private val render = screen.finish()

    @Test
    fun `an approval records one decision and starts nothing`() {
        val before = jdbc.channelRows(channel)
        val version = version()
        val seen = screen.see() + ("notes" to "소리까지 확인했다\n좋다")
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema("FinalVideoApprovalRequest"), Contracts.json.valueToTree(seen.body)))
        val decided = screen.decide(seen).json("Approval", 201)
        assertEquals(
            listOf("${render.id}", "1", "${seen.body["subjectHash"]}", "APPROVE"),
            listOf("subjectId", "subjectVersion", "subjectHash", "decision").map { decided[it].asString() },
        )
        assertEquals("APPROVED" to version + 1, state() to version())
        assertAudited("FINAL_VIDEO_APPROVED", decided)
        // 작업과 이벤트, 공급사 요청은 그대로다
        val after = jdbc.channelRows(channel)
        assertEquals(setOf("approvals", "audit_log", "contents", "idempotent_requests"), after.keys.filter { after[it] != before[it] }.toSet())
        assertEquals(1, after.getValue("approvals").size - before.getValue("approvals").size)

        val review = screen.read()
        assertEquals(decided["approvalId"], review["lastDecision"]["approvalId"])
        assertEquals("소리까지 확인했다\n좋다", review["lastDecision"]["notes"].asString())
        assertEquals("APPROVED", review["state"].asString())
        assertEquals(UUID.fromString(decided["approvalId"].asString()), effective())
    }

    /** 고칠 것이 없어도 1차 확인을 다시 접수하면 새 완성본을 만든다. */
    @Test
    fun `a rejected video is made again and never approved`() {
        val rejected = screen.decide(screen.see("REJECT")).json("Approval", 201)
        assertEquals("ASSETS_PENDING", state())
        assertAudited("FINAL_VIDEO_REJECTED", rejected)
        assertNull(effective())
        val old = screen.see()
        assertError(409, "CONTENT_STATE_CONFLICT", screen.decide(old))

        assertEquals(2, acceptFirstReview()["productionNo"].asInt())
        assertEquals("RENDER_READY", state())
        assertTrue(screen.read()["video"].isNull)
        // 새 완성본이 나온 뒤에도 앞의 것은 다시 승인할 수 없다
        val next = screen.finish()
        assertError(409, "APPROVAL_STALE", screen.decide(old))
        val seen = screen.see()
        assertEquals("${next.id}" to null, seen.renderId to seen.body["lastDecisionId"])
        val borrowed = SeenVideo(old.renderId, seen.body)
        assertError(409, "APPROVAL_STALE", screen.decide(borrowed))
        assertError(409, "APPROVAL_STALE", screen.decide(borrowed + ("lastDecisionId" to rejected["approvalId"].asString())))
        screen.decide(seen).json("Approval", 201)
    }

    @Test
    fun `sending the same request again changes nothing`() {
        val seen = screen.see()
        val key = randomKey()
        val first = screen.decide(seen, key)
        assertEquals(201, first.statusCode(), first.body())
        assertEquals(first.body(), screen.decide(seen, key).body())
        assertError(409, "IDEMPOTENCY_CONFLICT", screen.decide(seen + ("decision" to "REJECT"), key))
        // 새 키는 새 결정이다
        assertError(409, "CONTENT_STATE_CONFLICT", screen.decide(seen))
        assertDecided(1)
    }

    /** 두 번 누르기와 함께 온 승인과 반려. 모두 콘텐츠의 잠금을 기다린 뒤에 본다. */
    @ParameterizedTest
    @CsvSource("APPROVE, APPROVE", "APPROVE, REJECT")
    fun `only one of the decisions sent together is recorded`(first: String, second: String) {
        val seen = listOf(first, second).map { screen.see(it) }
        val responses = jdbc.whileLocked(mine.content) { waiting ->
            val sent = seen.map { CompletableFuture.supplyAsync { screen.decide(it) } }
            waiting(sent.size)
            sent
        }.map { it.join() }
        assertEquals(listOf(201, 409), responses.map { it.statusCode() }.sorted())
        assertError(409, "CONTENT_STATE_CONFLICT", responses.single { it.statusCode() == 409 })
        assertDecided(1)
        val key = randomKey()
        screen.finish()
        val again = screen.see(second)
        assertEquals(1, concurrently(4) { screen.decide(again, key).body() }.toSet().size)
        assertDecided(2)
    }

    @ParameterizedTest
    @ValueSource(strings = ["subjectVersion", "subjectHash", "lastDecisionId"])
    fun `every value the person saw is compared`(field: String) {
        val other = mapOf("subjectVersion" to 2, "subjectHash" to "0".repeat(64), "lastDecisionId" to "${UUID.randomUUID()}")
        for (decision in listOf("APPROVE", "REJECT")) {
            val seen = screen.see(decision)
            assertError(409, "APPROVAL_STALE", screen.decide(seen + (field to other[field])))
            assertError(400, "VALIDATION_FAILED", screen.decide(seen - field), "/$field")
        }
        assertUndecided()
    }

    @Test
    fun `a request with another shape is refused`() {
        val seen = screen.see()
        val wrong = listOf(
            "decision" to "HOLD", "subjectVersion" to 0, "subjectHash" to "A".repeat(64), "lastDecisionId" to "1", "notes" to " ", "other" to 1,
        )
        wrong.forEach { assertError(400, "VALIDATION_FAILED", screen.decide(seen + it), "/${it.first}") }
        assertError(400, "VALIDATION_FAILED", screen.decide(SeenVideo("1", seen.body)), "renderId")
        assertError(404, "RESOURCE_NOT_FOUND", screen.decide(SeenVideo("${UUID.randomUUID()}", seen.body)))
        assertUndecided()
    }

    /** 상태를 함께 바꾸지 않는 변화도 잠근 뒤에 찾는다. 접수가 잠금을 기다리는 동안 생긴 것도 같다. */
    @ParameterizedTest
    @EnumSource(Change::class)
    fun `a change after the review leaves nothing`(change: Change) {
        val seen = screen.see()
        change.apply(this)
        jdbc.setContentState(mine.content, ContentState.REVIEW_REQUIRED)
        assertError(409, "APPROVAL_STALE", screen.decide(seen))
        assertDecided(0)
        assertEquals("REVIEW_REQUIRED", state())
    }

    @Test
    fun `a change made while the decision waits is seen`() {
        val seen = screen.see()
        val response = jdbc.whileLocked(mine.content) { waiting ->
            CompletableFuture.supplyAsync { screen.decide(seen) }.also {
                waiting(1)
                Change.TOPIC.apply(this)
            }
        }.join()
        assertError(409, "APPROVAL_STALE", response)
        assertUndecided()
    }

    /** 제작이 더 유효하지 않으면 승인은 못 해도 반려해서 다시 만들 수 있다. */
    @ParameterizedTest
    @EnumSource(Change::class, names = ["CLIP", "EVIDENCE", "TOPIC", "SCRIPT_REAPPROVED"])
    fun `a video that can no longer be approved is still rejected`(change: Change) {
        change.apply(this)
        jdbc.setContentState(mine.content, ContentState.REVIEW_REQUIRED)
        assertError(409, "APPROVAL_STALE", screen.decide())
        screen.decide(screen.see("REJECT")).json("Approval", 201)
        assertEquals("ASSETS_PENDING", state())
    }

    /** 조회가 보인 이유와 접수가 거절한 이유가 같다. 반려는 받는다. */
    @ParameterizedTest
    @EnumSource(RightsStatus::class, names = ["CLEARED"], mode = EnumSource.Mode.EXCLUDE)
    fun `an approval is refused for the reasons the review showed`(rights: RightsStatus) {
        jdbc.setRights(mine.clips[1], rights.name)
        assertEquals(listOf(2), screen.problems().map { it["sceneNo"].asInt() })
        assertRefusedAsShown("/scenes/2")
        jdbc.setRights(mine.clips[0], "NOT_PUBLISHABLE")
        assertRefusedAsShown("/scenes/1", "/scenes/2")
        assertUndecided()
        screen.decide(screen.see("REJECT")).json("Approval", 201)
    }

    @Test
    fun `reasons for the whole video are refused together`() {
        jdbc.addRender(mine, mine.start(), mock = true, record = renderRecord(mine.clips).replace("${mine.clips[1]}", "${UUID.randomUUID()}"))
        assertEquals(2, screen.problems().size)
        assertRefusedAsShown("renderId")
        assertUndecided()
    }

    /** 1차 확인도 콘텐츠를 잠그고 접수한다. 먼저 온 것이 끝난 뒤의 상태로 판정해, 완성본과 상태가 어긋나지 않는다. */
    @ParameterizedTest
    @CsvSource("APPROVE, true, 409", "APPROVE, false, 202", "REJECT, true, 202", "REJECT, false, 202")
    fun `a first review sent together sees what came before it`(decision: String, decidedFirst: Boolean, accepted: Int) {
        val (seen, first) = screen.see(decision) to seeFirstReview()
        val requests = listOf({ screen.decide(seen) }, { sendFirstReview(first) }).let { if (decidedFirst) it else it.reversed() }
        val responses = jdbc.whileLocked(mine.content) { waiting ->
            requests.mapIndexed { index, send -> CompletableFuture.supplyAsync(send).also { waiting(index + 1) } }
        }.map { it.join() }.let { if (decidedFirst) it else it.reversed() }
        assertEquals(listOf(201, accepted), responses.map { it.statusCode() }, "${responses.map { it.body() }}")
        assertDecided(1)
        val renewed = decision == "REJECT" && decidedFirst
        assertEquals(if (renewed) 2 else 1, jdbc.count("productions WHERE content_id = ?", mine.content))
        assertEquals(if (decision == "APPROVE") "APPROVED" else if (renewed) "RENDER_READY" else "ASSETS_PENDING", state())
        assertEquals(decision == "APPROVE", effective() != null)
    }

    /** 상태를 되돌린 콘텐츠. 앞의 결정을 본 사람만 덮을 수 있다. */
    @Test
    fun `a decision made since the review is not overwritten`() {
        val seen = screen.see()
        val rejected = screen.decide(screen.see("REJECT")).json("Approval", 201)["approvalId"].asString()
        jdbc.setContentState(mine.content, ContentState.REVIEW_REQUIRED)
        assertError(409, "APPROVAL_STALE", screen.decide(seen))
        assertDecided(1)
        assertEquals(rejected, screen.see().body["lastDecisionId"])
        screen.decide().json("Approval", 201)
        assertEquals(listOf(1, 2), jdbc.sql("SELECT decision_no FROM approvals WHERE subject_id = ? ORDER BY 1").param(render.id).query(Int::class.java).list())
    }

    @ParameterizedTest
    @EnumSource(ContentState::class, names = ["REVIEW_REQUIRED"], mode = EnumSource.Mode.EXCLUDE)
    fun `content outside this step is refused`(state: ContentState) {
        val seen = listOf(screen.see(), screen.see("REJECT"))
        jdbc.setContentState(mine.content, state)
        seen.forEach { assertError(409, "CONTENT_STATE_CONFLICT", screen.decide(it)) }
        assertDecided(0)
    }

    @Test
    fun `only approvers of the channel decide`() {
        val seen = screen.see()
        val stranger = jdbc.addUser(passwords).also { jdbc.addMember(jdbc.addChannel(), it, "OWNER") }.openSession(port)
        assertError(404, "RESOURCE_NOT_FOUND", screen.decide(seen, session = stranger))
        for (role in listOf("VIEWER", "EDITOR")) {
            for (decision in listOf(seen, screen.see("REJECT"))) {
                assertError(403, "CHANNEL_ACCESS_DENIED", screen.decide(decision, session = member(role)))
            }
        }
        assertUndecided()
        screen.decide(seen, session = member("REVIEWER")).json("Approval", 201)
    }

    /** 권한은 처음 누를 때가 아니라 적을 때 본다. 이미 받은 답을 다시 달라는 것도 같다. */
    @Test
    fun `a role taken away stops the decision and its replay`() {
        val reviewer = jdbc.addUser(passwords).also { jdbc.addMember(channel, it, "REVIEWER") }
        val session = reviewer.openSession(port)
        fun role(name: String) =
            jdbc.sql("UPDATE channel_members SET role = ? WHERE channel_id = ? AND user_id = ?").params(name, channel, reviewer.id).update()
        val (seen, key) = screen.see() to randomKey()
        val waited = jdbc.whileLocked(mine.content) { waiting ->
            CompletableFuture.supplyAsync { screen.decide(seen, key, session) }.also {
                waiting(1)
                role("EDITOR")
            }
        }.join()
        assertError(403, "CHANNEL_ACCESS_DENIED", waited)
        assertUndecided()

        role("REVIEWER")
        val saved = screen.decide(seen, key, session)
        assertEquals(201, saved.statusCode(), saved.body())
        role("EDITOR")
        assertError(403, "CHANNEL_ACCESS_DENIED", screen.decide(seen, key, session))
        jdbc.sql("DELETE FROM channel_members WHERE channel_id = ? AND user_id = ?").params(channel, reviewer.id).update()
        assertError(404, "RESOURCE_NOT_FOUND", screen.decide(seen, key, session))
    }

    @ParameterizedTest
    @ValueSource(strings = ["contents", "channels"])
    fun `an archived content takes no decision`(table: String) {
        // 값이 달라도 보관한 것을 먼저 알린다
        val seen = listOf(screen.see(), screen.see("REJECT"), screen.see() + ("subjectVersion" to 2))
        val id = if (table == "contents") mine.content else channel
        fun archive(at: String) = jdbc.sql("UPDATE $table SET archived_at = $at WHERE id = ?").param(id).update()
        archive("now()")
        seen.forEach { assertError(409, "CONTENT_STATE_CONFLICT", screen.decide(it)) }
        archive("NULL")
        assertUndecided()
        screen.decide(seen[0]).json("Approval", 201)
    }

    @ParameterizedTest
    @CsvSource("INSERT, approvals", "UPDATE, contents", "INSERT, audit_log", "INSERT, idempotent_requests")
    fun `a failed write leaves nothing and the key can be reused`(event: String, table: String) {
        val (seen, key) = screen.see() to randomKey()
        val before = jdbc.channelRows(channel)
        jdbc.whileFailing(event, table, "NEW.channel_id = '$channel'") {
            assertError(500, "INTERNAL_ERROR", screen.decide(seen, key))
        }
        assertEquals(before, jdbc.channelRows(channel))
        screen.decide(seen, key).json("Approval", 201)
    }

    /** 승인은 남지만 쓸 수 없다. 완성본을 내보내는 쪽은 저장한 승인이 아니라 이 판정을 본다. */
    @ParameterizedTest
    @EnumSource(Change::class)
    fun `an approval ends when what it covers changes`(change: Change) {
        screen.decide().json("Approval", 201)
        assertNotEquals(null, effective())
        change.apply(this)
        assertNull(effective())
        assertDecided(1)
    }

    /** 연결을 풀었다가 같은 파일을 다시 연결하면 해시와 제작은 승인할 때와 같아진다. 그래도 거둔 승인은 살아나지 않는다. */
    @Test
    fun `an approval taken back does not come back with the same file`() {
        val approval = screen.decide().json("Approval", 201)
        relink()
        assertEquals("ASSETS_PENDING", state())
        val review = screen.read()
        assertEquals(approval["subjectHash"] to 0, review["video"]["subjectHash"] to review["problems"].size())
        assertNull(effective())
        assertEquals(2, acceptFirstReview()["productionNo"].asInt())
        assertNull(effective())
        screen.finish()
        assertNull(effective())
        assertDecided(1)
    }

    /** 앞 상태로 돌아갔거나 멈춘 콘텐츠의 승인은 남아 있어도 쓰지 않는다. 업로드를 시작한 뒤에는 계속 쓴다. */
    @Test
    fun `an approval is effective only while the content is past it`() {
        screen.decide().json("Approval", 201)
        val effective = ContentState.entries.filter {
            jdbc.setContentState(mine.content, it)
            effective() != null
        }
        assertEquals(ContentState.entries.filter { it.isFinalVideoApproved() }, effective)
    }

    /** 승인한 뒤 근거가 끝났다. 근거를 연결하지 않은 대본의 승인은 유효해 다시 승인할 수 없으므로, 영상을 다시 연결해 돌아간다. */
    @Test
    fun `an approved video whose evidence ended is made again through its clips`() {
        val first = seeFirstReview()
        screen.decide().json("Approval", 201)
        mine.decideEvidence(ApprovalDecision.REJECT)
        assertNull(effective())
        mine.decideEvidence()
        assertThrows<ContentStateConflictException> { mine.script.submit(mine.revision) }
        assertError(409, "CONTENT_STATE_CONFLICT", screen.decide(screen.see("REJECT")))
        assertError(409, "CONTENT_STATE_CONFLICT", sendFirstReview(first))
        relink()
        assertEquals(2, acceptFirstReview()["productionNo"].asInt())
        screen.finish()
        screen.decide().json("Approval", 201)
        assertNotEquals(null, effective())
    }

    @Test
    fun `an approval ends when the rights are withdrawn or another decision follows`() {
        assertNull(effective())
        screen.decide().json("Approval", 201)
        listOf("REVIEW_REQUIRED", "NOT_PUBLISHABLE").forEach {
            jdbc.setRights(mine.clips[0], it)
            assertNull(effective(), it)
        }
        // 다시 확인하면 막을 것은 없지만 기록이 달라 앞의 승인은 살아나지 않는다
        jdbc.setRights(mine.clips[0], "CLEARED")
        assertEquals(emptyList<JsonNode>(), screen.problems())
        assertNull(effective())

        jdbc.setContentState(mine.content, ContentState.REVIEW_REQUIRED)
        screen.decide().json("Approval", 201)
        assertNotEquals(null, effective())
        jdbc.setContentState(mine.content, ContentState.REVIEW_REQUIRED)
        screen.decide(screen.see("REJECT")).json("Approval", 201)
        // 상태만 승인한 것으로 돌려도 마지막 결정은 반려다
        jdbc.setContentState(mine.content, ContentState.APPROVED)
        assertNull(effective())
    }

    /** 지금 대상과 다른 해시로 남은 승인. 앱은 이렇게 적지 않는다. */
    @Test
    fun `an approval of another hash is not effective`() {
        jdbc.sql(
            """
            INSERT INTO approvals (id, channel_id, kind, subject_id, render_id, subject_version, subject_hash, decision_no, decision,
                                   actor_id, trace_id)
            VALUES (gen_random_uuid(), ?, 'FINAL_VIDEO', ?, ?, 1, repeat('a', 64), 1, 'APPROVE', ?, 'trace')
            """,
        ).params(channel, render.id, render.id, owner.id).update()
        assertNull(effective())
        assertEquals(1, screen.see().body["lastDecisionId"].let { jdbc.count("approvals WHERE id = ?::uuid", it!!) })
    }

    @Test
    fun `the effective approval is judged only inside a transaction of its channel`() {
        assertThrows<IllegalTransactionStateException> { videos.findEffective(channel, mine.content) }
        assertThrows<ResourceNotFoundException> { transactions.execute { videos.findEffective(jdbc.addChannel(), mine.content) } }
        // 스냅샷을 고정하면 잠근 뒤에도 방금 거둔 승인을 유효한 것으로 읽는다
        val fixed = TransactionTemplate(transactions.transactionManager!!).apply { isolationLevel = TransactionDefinition.ISOLATION_REPEATABLE_READ }
        assertThrows<IllegalStateException> { fixed.execute { videos.findEffective(channel, mine.content) } }
    }

    private fun effective(): UUID? = transactions.execute { videos.findEffective(channel, mine.content) }?.id

    private fun member(role: String): TestSession = jdbc.addUser(passwords).also { jdbc.addMember(channel, it, role) }.openSession(port)

    /** 1차 확인 화면처럼 읽은 값을 그대로 접수한다. */
    private fun acceptFirstReview(): JsonNode = sendFirstReview(seeFirstReview()).json("AcceptedProduction", 202)

    private fun seeFirstReview(): String {
        val seen = request(port, "GET", "/api/v1/contents/${mine.content}/first-review", *session.headers).json("FirstReview")
        val body = mapOf(
            "topicHash" to seen["topic"]["subjectHash"], "researchRevision" to seen["evidence"]["subjectVersion"],
            "evidenceHash" to seen["evidence"]["subjectHash"], "revisionNo" to seen["script"]["subjectVersion"],
            "scriptHash" to seen["script"]["subjectHash"], "productionHash" to seen["production"]["subjectHash"],
            "productionSettingsVersion" to seen["productionSettingsVersion"],
        )
        return Contracts.json.writeValueAsString(body)
    }

    private fun sendFirstReview(body: String): HttpResponse<String> = request(
        port, "POST", "/api/v1/contents/${mine.content}/first-approvals", *session.headers, "Idempotency-Key", randomKey(), body = body,
    )

    /** 첫 장면의 영상을 풀었다가 같은 파일을 같은 값으로 다시 연결한다. */
    private fun relink() {
        val path = "/api/v1/revisions/${mine.revision.id}/scenes/${mine.scenes[0]}/video"
        val clip = mapOf(
            "assetId" to mine.clips[0], "tool" to "MUSE", "visibleWatermark" to false, "width" to 720, "height" to 1280,
            "durationMs" to 8000, "hasAudio" to true, "voiceChecked" to true,
        )
        for ((method, body) in listOf("DELETE" to null, "PUT" to Contracts.json.writeValueAsString(clip))) {
            request(port, method, path, *session.headers, "If-Match", "\"${version()}\"", body = body).json("SceneVideos")
        }
    }

    /** 조회의 이유를 자리별로 모은 것이 거절한 이유와 같다. */
    private fun assertRefusedAsShown(vararg paths: String) {
        val shown = screen.problems().groupBy({ if (it["sceneNo"].isNull) "renderId" else "/scenes/${it["sceneNo"].asInt()}" }) { it["reason"].asString() }
        val refused = screen.decide()
        assertError(422, "UNPROCESSABLE_REQUEST", refused, *paths)
        assertEquals(shown.mapValues { it.value.joinToString(" · ") }, refused.reasons())
    }

    private fun HttpResponse<String>.reasons(): Map<String, String> =
        Contracts.json.readTree(body())["details"].values().associate { it["path"].asString() to it["reason"].asString() }

    private fun assertAudited(action: String, decided: JsonNode) {
        val rows = jdbc.sql("SELECT safe_details::text FROM audit_log WHERE channel_id = ? AND action = ? AND entity_type = 'CONTENT' AND entity_id = ? AND actor_id = ?")
            .params(channel, action, mine.content, owner.id).query(String::class.java).list()
        assertEquals(
            mapOf("renderId" to "${render.id}", "approvalId" to decided["approvalId"].asString()),
            Contracts.json.readTree(rows.single()).properties().associate { it.key to it.value.asString() },
        )
    }

    private fun assertDecided(count: Int) {
        assertEquals(count, jdbc.count("approvals WHERE channel_id = ? AND kind = 'FINAL_VIDEO'", channel))
        assertEquals(count, jdbc.count("audit_log WHERE channel_id = ? AND action LIKE 'FINAL_VIDEO_%'", channel))
    }

    private fun assertUndecided() {
        assertDecided(0)
        assertEquals("REVIEW_REQUIRED", state())
    }

    private fun state(): String = jdbc.sql("SELECT state FROM contents WHERE id = ?").param(mine.content).query(String::class.java).single()

    private fun version(): Int = jdbc.sql("SELECT version FROM contents WHERE id = ?").param(mine.content).query(Int::class.java).single()
}
