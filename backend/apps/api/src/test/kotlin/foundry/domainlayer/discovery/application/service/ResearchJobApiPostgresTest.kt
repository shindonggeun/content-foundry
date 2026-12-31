package foundry.domainlayer.discovery.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.content.application.service.EvidenceDecisions
import foundry.domainlayer.content.application.service.ScriptApprovals
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.discovery.application.port.out.ClaimPackWriter
import foundry.domainlayer.discovery.domain.model.Claim
import foundry.domainlayer.discovery.domain.model.ClaimPack
import foundry.domainlayer.discovery.domain.model.ClaimSubject
import foundry.domainlayer.discovery.domain.model.ClaimType
import foundry.domainlayer.discovery.domain.model.ResearchRevision
import foundry.domainlayer.job.application.port.out.InboxStore
import foundry.domainlayer.job.application.port.out.JobStore
import foundry.domainlayer.job.application.port.out.ProductionPauseStore
import foundry.domainlayer.job.application.service.JobAcceptance
import foundry.domainlayer.job.domain.model.AcceptResult
import foundry.domainlayer.job.domain.model.JobCommand
import foundry.domainlayer.job.domain.model.JobType
import foundry.domainlayer.job.domain.model.ProductionPause
import foundry.global.hash.stableHash
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.StoredResponse
import foundry.support.Contracts
import foundry.support.PostgresApiTest
import foundry.support.TestPostgres
import foundry.support.TestSession
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.apiPort
import foundry.support.assertError
import foundry.support.blocksAnother
import foundry.support.concurrently
import foundry.support.count
import foundry.support.errorWithoutTraceId
import foundry.support.eventually
import foundry.support.json
import foundry.support.newChannel
import foundry.support.newContent
import foundry.support.newTopic
import foundry.support.randomKey
import foundry.support.request
import foundry.support.startApi
import foundry.support.startRun
import foundry.support.whileFailing
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.ApplicationContext
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** P2-57, P2-60. 주제의 조사 작업을 접수하고 조회한다. 조사할 handler 는 아직 없어 작업을 실행하지 않는다. V41 의 제약은 PostgresMigrationTest 가 본다. */
@PostgresApiTest
@Timeout(60)
class ResearchJobApiPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val packs: ClaimPackWriter,
    private val pauses: ProductionPauseStore,
    private val transactions: TransactionTemplate,
    private val beans: ApplicationContext,
) {
    private val owner = jdbc.addUser(passwords, admin = true)
    private val session = owner.openSession(port)
    private val channel = newChannel(port, session)
    private val topic = newTopic(port, session, channel)

    @Test
    fun `a request leaves one job, its command, its run and its audit`() {
        save(3)
        val key = randomKey()
        val before = topicStatus()
        val editor = jdbc.addUser(passwords).also { jdbc.addMember(channel, it, "EDITOR") }
        val response = start(version = 3, key = key, session = editor.openSession(port))
        val accepted = response.json("JobAccepted", 202)
        val job = response.jobId()
        assertEquals(listOf("READY", "/api/v1/jobs/$job"), listOf("status", "statusUrl").map { accepted[it].asString() })
        assertEquals("/api/v1/jobs/$job", response.headers().firstValue("Location").orElse(null))

        val row = jdbc.sql("SELECT * FROM jobs WHERE id = ?").param(job).query().singleRow()
        val expected = mapOf(
            "channel_id" to channel, "subject_type" to "TOPIC", "subject_id" to topic, "topic_id" to topic, "subject_version" to 3,
            "type" to "TOPIC_RESEARCH", "revision_id" to null, "script_approval_id" to null,
        )
        assertEquals(expected, expected.mapValues { (name, _) -> row[name] })
        val run = jdbc.sql("SELECT * FROM research_runs WHERE id = ?").param(job).query().singleRow().filterValues { it != null }
        val first = mapOf(
            "id" to job, "channel_id" to channel, "topic_id" to topic, "base_research_revision" to 3, "started_by" to "USER",
            "requested_by" to editor.id, "stage" to "COLLECT", "rewrite_count" to 0,
        ) + listOf("created_at", "updated_at").associateWith { row["created_at"] }
        assertEquals(first, run)
        assertEquals(1, jdbc.count("audit_log WHERE action = 'JOB_REQUESTED' AND entity_id = ?", job))
        val stored = "idempotent_requests WHERE channel_id = ? AND operation = 'startResearchJob' AND id::text = ?"
        val input = Contracts.json.readTree("${row["input"]}")
        assertEquals(setOf("requestId"), input.propertyNames().toSet())
        assertEquals(1, jdbc.count(stored, channel, input["requestId"].asString()))
        assertRecorded(1)
        assertEquals(before, topicStatus())

        val sent = "SELECT envelope::text FROM outbox_events WHERE job_id = ? AND topic_suffix = 'job.research.v1' AND partition_key = ?"
        val envelope = Contracts.json.readTree(jdbc.sql(sent).params(job, "$job").query(String::class.java).single())
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.schema("kafka/event-envelope-v1.schema.json"), envelope))
        val names = mapOf(
            "eventType" to "TOPIC_RESEARCH_REQUESTED", "aggregateType" to "TOPIC", "aggregateId" to "$topic", "topicId" to "$topic",
            "subjectVersion" to "3", "dispatchGeneration" to "1",
        )
        assertEquals(names, names.mapValues { (name, _) -> envelope[name].asString() })
    }

    /** 접수를 끈 뒤에도 앞에서 받은 답은 돌려주고, 새 요청만 막는다. */
    @Test
    fun `the same key answers the first response`() {
        val key = randomKey()
        val first = start(key = key).also { it.json("JobAccepted", 202) }
        assertEquals(first.body(), start(key = key).also { assertEquals(202, it.statusCode()) }.body())
        assertError(409, "IDEMPOTENCY_CONFLICT", start(version = 1, key = key))
        assertError(409, "IDEMPOTENCY_CONFLICT", start(key = key, topic = newTopic(port, session, channel)))
        startApi("RESEARCH_JOB_ACCEPT=false") { api ->
            assertEquals(first.body(), start(key = key, port = api.apiPort).also { assertEquals(202, it.statusCode()) }.body())
        }
        assertRecorded(1)
    }

    /** 조사할 worker 가 없는 환경의 값이다. */
    @ParameterizedTest
    @ValueSource(strings = ["", "false"])
    fun `nothing is accepted until the environment allows it`(value: String) {
        val key = randomKey()
        startApi("RESEARCH_JOB_ACCEPT=$value") { api -> assertError(409, "JOB_STATE_CONFLICT", start(key = key, port = api.apiPort)) }
        assertRecorded(0)
        start(key = key).json("JobAccepted", 202)
        assertRecorded(1)
    }

    @Test
    fun `simultaneous requests start one job`() {
        val responses = concurrently(6) { start() }
        assertEquals(listOf(202) + List(5) { 409 }, responses.map { it.statusCode() }.sorted())
        responses.filter { it.statusCode() == 409 }.forEach { assertError(409, "JOB_STATE_CONFLICT", it) }
        assertRecorded(1)
        // 다른 주제는 막지 않는다
        start(topic = newTopic(port, session, channel)).json("JobAccepted", 202)
    }

    /** 본문의 값은 접수할 때 가장 최근 조사 회차다. 조사한 적이 없으면 0 이다. */
    @Test
    fun `only the latest research can be continued`() {
        assertError(409, "VERSION_CONFLICT", start(version = 1))
        listOf(1, 2).forEach(::save)
        listOf(0, 1, 3).forEach { assertError(409, "VERSION_CONFLICT", start(version = it)) }
        assertRecorded(0)
        start(version = 2).json("JobAccepted", 202)
        // 진행 중인 작업보다 지난 회차가 먼저다
        assertError(409, "VERSION_CONFLICT", start(version = 1))
        assertRecorded(1)
    }

    @ParameterizedTest
    @ValueSource(strings = ["HOLD", "REJECTED"])
    fun `a closed topic is not researched`(status: String) {
        jdbc.sql("UPDATE topics SET status = ? WHERE id = ?").params(status, topic).update()
        assertError(422, "UNPROCESSABLE_REQUEST", start(), "topicId")
        assertRecorded(0)
    }

    /** 유일 인덱스도 둘째 작업을 막지만 주제의 상태를 먼저 답한다. */
    @Test
    fun `an unfinished job is reported before a closed topic`() {
        start().json("JobAccepted", 202)
        jdbc.sql("UPDATE topics SET status = 'HOLD' WHERE id = ?").param(topic).update()
        assertError(409, "JOB_STATE_CONFLICT", start())
        assertRecorded(1)
    }

    /** 조사는 새 회차를 만들어 승인을 무효로 한다. 이미 무효가 된 승인은 막지 않는다. */
    @ParameterizedTest
    @ValueSource(strings = ["REJECTED", "RESEARCHED"])
    fun `evidence approved for the latest research is not researched again`(ended: String) {
        save(1)
        decideEvidence(ApprovalDecision.APPROVE)
        assertError(422, "UNPROCESSABLE_REQUEST", start(version = 1), "topicId")
        assertRecorded(0)
        if (ended == "REJECTED") decideEvidence(ApprovalDecision.REJECT) else save(2)
        start(version = if (ended == "REJECTED") 1 else 2).json("JobAccepted", 202)
        assertRecorded(1)
    }

    @Test
    fun `editors start research and outsiders see nothing`() {
        assertError(403, "CHANNEL_ACCESS_DENIED", start(session = member("VIEWER")))
        val stranger = jdbc.addUser(passwords, admin = true).openSession(port)
        val hidden = listOf(topic, UUID.randomUUID()).map { start(session = stranger, topic = it) }
        hidden.forEach { assertError(404, "RESOURCE_NOT_FOUND", it) }
        assertEquals(1, hidden.map(::errorWithoutTraceId).toSet().size)
        val path = "/api/v1/topics/$topic/research-jobs"
        val withoutToken = request(port, "POST", path, "Cookie", session.cookie, "Idempotency-Key", randomKey(), body = body(0))
        assertError(403, "CSRF_TOKEN_INVALID", withoutToken)
        assertRecorded(0)
    }

    /** 처음의 202 를 다시 답하기 전에 지금의 역할을 본다. */
    @Test
    fun `the same key is refused once the editor lost the role`() {
        val editor = jdbc.addUser(passwords).also { jdbc.addMember(channel, it, "EDITOR") }
        val session = editor.openSession(port)
        val key = randomKey()
        start(key = key, session = session).json("JobAccepted", 202)
        jdbc.sql("UPDATE channel_members SET role = 'VIEWER' WHERE channel_id = ? AND user_id = ?").params(channel, editor.id).update()
        assertError(403, "CHANNEL_ACCESS_DENIED", start(key = key, session = session))
    }

    /** 주제를 기다리는 사이 역할이 바뀌면 접수하지 않는다. */
    @Test
    fun `the role is checked again after waiting for the topic`() {
        val editor = jdbc.addUser(passwords).also { jdbc.addMember(channel, it, "EDITOR") }
        val session = editor.openSession(port)
        val response = whileHolding("SELECT 1 FROM topics WHERE id = '$topic' FOR UPDATE", { start(session = session) }) {
            jdbc.sql("UPDATE channel_members SET role = 'VIEWER' WHERE channel_id = ? AND user_id = ?").params(channel, editor.id).update()
        }
        assertError(403, "CHANNEL_ACCESS_DENIED", response)
        assertRecorded(0)
    }

    @Test
    fun `an archived or paused channel starts nothing`() {
        val key = randomKey()
        val archive = "/api/v1/channels/$channel/archive"
        assertEquals(204, request(port, "PUT", archive, *session.headers).statusCode())
        assertError(409, "CONTENT_STATE_CONFLICT", start(key = key))
        assertEquals(204, request(port, "DELETE", archive, *session.headers).statusCode())
        pauses.change(ProductionPause.Channel(channel), true)
        assertError(409, "JOB_STATE_CONFLICT", start(key = key))
        pauses.change(ProductionPause.Channel(channel), false)
        assertRecorded(0)
        start(key = key).json("JobAccepted", 202)
    }

    @ParameterizedTest
    @ValueSource(strings = ["jobs", "outbox_events", "audit_log", "research_runs"])
    fun `a failed write leaves nothing and the key can be reused`(table: String) {
        val key = randomKey()
        jdbc.whileFailing("INSERT", table, "NEW.channel_id = '$channel'") { assertError(500, "INTERNAL_ERROR", start(key = key)) }
        assertRecorded(0)
        start(key = key).json("JobAccepted", 202)
        assertRecorded(1)
    }

    /** 사람을 기다리는 작업도 끝나지 않은 것이다. */
    @ParameterizedTest
    @CsvSource(
        "SUCCEEDED, 202", "FAILED, 202", "CANCELLED, 202", "RETRY_WAIT, 409", "AWAITING_INPUT, 409", "BLOCKED, 409",
        "NEEDS_RECONCILIATION, 409",
    )
    fun `the same research starts again only after the last job ended`(status: String, expected: Int) {
        val first = start().jobId()
        move(first, status)
        val response = start()
        assertEquals(expected, response.statusCode(), response.body())
        if (expected == 409) assertError(409, "JOB_STATE_CONFLICT", response)
        assertRecorded(if (expected == 202) 2 else 1)
    }

    /** 새로 접수한 뒤 앞의 실패를 다시 열면 같은 주제를 두 번 조사한다. */
    @Test
    fun `a failed job is not opened again beside a newer one`() {
        val failed = start().jobId()
        move(failed, "FAILED")
        val newer = start().jobId()
        val before = state(failed) to state(newer)
        assertError(409, "JOB_STATE_CONFLICT", reconcile(failed, "REDISPATCH", "FAILED"))
        assertEquals(before, state(failed) to state(newer))
        assertRecorded(2)

        move(newer, "CANCELLED")
        assertEquals("READY", reconcile(failed, "REDISPATCH", "FAILED").json("JobAccepted", 202)["status"].asString())
        assertError(409, "JOB_STATE_CONFLICT", start())
    }

    /** 다시 여는 쪽은 주제를 잠그지 않는다. 커밋하기 전에 온 접수는 기다렸다가 409 를 받는다. */
    @Test
    fun `a request that meets an uncommitted reopening is refused`() {
        val failed = start().jobId()
        move(failed, "FAILED")
        val response = whileHolding("UPDATE jobs SET status = 'READY' WHERE id = '$failed'", { start() })
        assertError(409, "JOB_STATE_CONFLICT", response)
        assertRecorded(1)
    }

    /** 반대로 새 작업이 커밋되기 전에 앞의 실패를 다시 열어도 둘 중 하나만 열린다. */
    @Test
    fun `a reopening that meets an uncommitted job is refused`() {
        val (failed, newer) = List(2) { start().jobId().also { move(it, "FAILED") } }
        val before = state(failed)
        val sql = "UPDATE jobs SET status = 'READY' WHERE id = '$newer'"
        assertError(409, "JOB_STATE_CONFLICT", whileHolding(sql, { reconcile(failed, "REDISPATCH", "FAILED") }))
        assertEquals(before, state(failed))
    }

    /** 구독에 보낸 요청의 결과를 모를 수 있어, 다시 실행하는 것은 사람이 확인한 뒤다. */
    @Test
    fun `research is redone only by the owner`() {
        val job = start().jobId()
        move(job, "FAILED")
        val editor = member("EDITOR")
        val headers = arrayOf(*editor.headers, "Idempotency-Key", randomKey())
        assertError(409, "JOB_STATE_CONFLICT", request(port, "POST", "/api/v1/jobs/$job/retry", *headers))
        assertError(403, "CHANNEL_ACCESS_DENIED", reconcile(job, "REDISPATCH", "FAILED", editor))
        val shown = job(job)["actions"]["retry"]
        assertEquals(false to "NEEDS_RECONCILIATION", shown["allowed"].asBoolean() to shown["reasonCode"].asString())
        reconcile(job, "REDISPATCH", "FAILED").json("JobAccepted", 202)
        assertEquals(2, jdbc.count("outbox_events WHERE job_id = ? AND event_type = 'TOPIC_RESEARCH_REQUESTED'", job))
        // 다시 연 작업은 앞의 실행을 이어 간다
        assertEquals(1, jdbc.count("research_runs WHERE topic_id = ?", topic))
    }

    /** 승인을 확인할 revision 이 없어도 worker 가 수락한다. 실행 중에 취소하거나 lease 를 잃으면 사람이 대조할 때까지 열려 있다. */
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `an interrupted run waits for a person`(cancelled: Boolean) {
        val job = start().jobId()
        run(job)
        if (cancelled) {
            val headers = arrayOf(*session.headers, "Idempotency-Key", randomKey())
            request(port, "POST", "/api/v1/jobs/$job/cancel", *headers).json("JobAccepted", 202)
        } else {
            // 가장 먼저 만료된 것부터 회수하므로 다른 테스트가 남긴 작업은 건드리지 않는다
            jdbc.sql("UPDATE jobs SET lease_until = now() - interval '10 years' WHERE id = ?").param(job).update()
            val external = JobType.entries.filter { it.externalEffect }.toSet()
            transactions.executeWithoutResult { beans.getBean(JobStore::class.java).reclaimExpired(external, limit = 1) }
        }
        assertEquals("NEEDS_RECONCILIATION", job(job)["status"].asString())
        assertError(409, "JOB_STATE_CONFLICT", start())
        reconcile(job, "ABANDON", "NEEDS_RECONCILIATION").json("JobAccepted", 202)
        if (cancelled) {
            // 앞의 실행은 lease 가 끝날 때까지 취소된 줄 모르고 요청을 보낼 수 있다
            assertError(409, "JOB_STATE_CONFLICT", start())
            jdbc.sql("UPDATE jobs SET next_run_at = now() - interval '1 second' WHERE id = ?").param(job).update()
        }
        start().json("JobAccepted", 202)
    }

    /** 재시도를 기다리다 취소한 작업은 실행 중이 아니므로 예정한 시각까지 기다리지 않는다. */
    @Test
    fun `a job cancelled while it waits does not hold the topic`() {
        val job = start().jobId()
        run(job)
        jdbc.sql("UPDATE job_attempts SET ended_at = now(), outcome = 'RETRYABLE_ERROR' WHERE job_id = ?").param(job).update()
        jdbc.sql(
            """
            UPDATE jobs SET status = 'RETRY_WAIT', lease_token = NULL, lease_until = NULL, worker_id = NULL,
                next_run_at = now() + interval '1 hour'
            WHERE id = ?
            """,
        ).param(job).update()
        val headers = arrayOf(*session.headers, "Idempotency-Key", randomKey())
        request(port, "POST", "/api/v1/jobs/$job/cancel", *headers).json("JobAccepted", 202)
        start().json("JobAccepted", 202)
    }

    @Test
    fun `progress is read by topic`() {
        val first = start().jobId()
        move(first, "FAILED")
        val second = start().jobId()
        val sibling = newTopic(port, session, channel)
        val other = start(topic = sibling).jobId()
        val run = session.startRun(port, channel)

        val viewer = member("VIEWER")
        val shown = job(second, viewer)
        val expected = mapOf("subjectType" to "TOPIC", "topicId" to "$topic", "type" to "TOPIC_RESEARCH", "status" to "READY")
        assertEquals(expected, expected.mapValues { (name, _) -> shown[name].asString() })
        assertTrue(shown["contentId"].isNull && shown["revisionId"].isNull)
        assertTrue(job(run)["topicId"].isNull)

        assertEquals(listOf(run, other, second, first), list())
        assertEquals(listOf(second, first), list("topicId=$topic", viewer))
        assertEquals(listOf(first), list("topicId=$topic&status=FAILED"))
        assertEquals(emptyList<UUID>(), list("topicId=$topic&contentId=${newContent(port, session, topic)}"))
        assertEquals(emptyList<UUID>(), list("topicId=${UUID.randomUUID()}"))
        val page = request(port, "GET", "/api/v1/channels/$channel/jobs?topicId=$topic&limit=1", *session.headers).json("JobPage")
        assertEquals(listOf(first), list("topicId=$topic&limit=1&cursor=${page["nextCursor"].asString()}"))

        val theirs = newChannel(port, session)
        val foreign = newTopic(port, session, theirs)
        start(topic = foreign).json("JobAccepted", 202)
        assertEquals(emptyList<UUID>(), list("topicId=$foreign"))
    }

    /** 배포하는 동안 뒤의 버전이 만든 주제 작업은 이 버전이 모르는 종류다. 목록에서 빼고 조사의 접수를 막지 않는다. */
    @Test
    fun `a topic job of an unknown type is left alone`() {
        val future = start().jobId()
        jdbc.sql("UPDATE jobs SET type = 'FUTURE_TOPIC_JOB' WHERE id = ?").param(future).update()
        assertEquals(emptyList<UUID>(), list("topicId=$topic"))
        val job = start().jobId()
        assertEquals(listOf(job), list("topicId=$topic"))
    }

    private fun start(
        version: Int = 0, key: String = randomKey(), session: TestSession = this.session, topic: UUID = this.topic, port: Int = this.port,
    ): HttpResponse<String> {
        val path = "/api/v1/topics/$topic/research-jobs"
        return request(port, "POST", path, *session.headers, "Idempotency-Key", key, body = body(version))
    }

    private fun body(version: Int): String {
        val body = Contracts.json.createObjectNode().put("subjectVersion", version)
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema("ResearchJobCreate"), body))
        return "$body"
    }

    private fun HttpResponse<String>.jobId(): UUID = UUID.fromString(json("JobAccepted", 202)["jobId"].asString())

    private fun reconcile(job: UUID, resolution: String, status: String, session: TestSession = this.session): HttpResponse<String> {
        val body = Contracts.json.createObjectNode().put("resolution", resolution).put("status", status).put("dispatchGeneration", 1)
        val headers = arrayOf(*session.headers, "Idempotency-Key", randomKey())
        return request(port, "POST", "/api/v1/jobs/$job/reconcile", *headers, body = "$body")
    }

    private fun job(job: UUID, session: TestSession = this.session): JsonNode =
        request(port, "GET", "/api/v1/jobs/$job", *session.headers).json("Job")

    private fun list(query: String = "", session: TestSession = this.session): List<UUID> =
        request(port, "GET", "/api/v1/channels/$channel/jobs?$query", *session.headers).json("JobPage")["items"].values()
            .map { UUID.fromString(it["jobId"].asString()) }

    private fun move(job: UUID, status: String) =
        assertEquals(1, jdbc.sql("UPDATE jobs SET status = ? WHERE id = ?").params(status, job).update())

    /** worker 가 명령을 받아 실행을 시작한 것과 같다. */
    private fun run(job: UUID) {
        val (jobs, inbox) = beans.getBean(JobStore::class.java) to beans.getBean(InboxStore::class.java)
        val approvals = beans.getBean(ScriptApprovals::class.java)
        val acceptance = JobAcceptance(jobs, inbox, approvals, pauses, "test-worker", Duration.ofMinutes(1))
        val command = JobCommand(UUID.randomUUID(), "trace", channel, 0, job, 1, JobType.TOPIC_RESEARCH)
        assertTrue(transactions.execute { acceptance.accept(command) } is AcceptResult.Accepted)
    }

    /** 다른 연결이 [sql] 을 커밋하지 않은 채 [send] 가 기다리게 하고, [meanwhile] 뒤에 커밋한다. */
    private fun whileHolding(
        sql: String, send: () -> HttpResponse<String>, meanwhile: () -> Unit = {},
    ): HttpResponse<String> = TestPostgres.connect().use { holder ->
        holder.autoCommit = false
        holder.createStatement().execute(sql)
        val response = CompletableFuture.supplyAsync(send)
        eventually { holder.blocksAnother() }
        meanwhile()
        holder.commit()
        response.get(10, TimeUnit.SECONDS)
    }

    /** 사실이 아닌 주장만 있어 근거 없이도 승인할 수 있는 회차. */
    private fun save(number: Int) = packs.save(
        ClaimPack(
            ResearchRevision(channel, topic, number),
            listOf(Claim(ClaimSubject(UUID.randomUUID(), 1, "수리선은 멋지다.", "범위", ClaimType.OPINION), emptyList())),
        ),
        emptyList(),
    )

    private fun decideEvidence(decision: ApprovalDecision) {
        val latest = checkNotNull(beans.getBean(SealedResearchReader::class.java).find(ResearchRevision(channel, topic, 1)))
        val last = beans.getBean(EvidenceDecisions::class.java).findLatest(channel, topic)?.id
        beans.getBean(EvidenceApprovals::class.java).decide(
            Actor(owner.id, owner.loginId, admin = false), topic, NewEvidenceDecision(decision, 1, latest.subjectHash, last),
            IdempotentRequest("approveEvidence", randomKey(), stableHash("test")), "trace",
        ) { StoredResponse(201, "{}") }
    }

    private fun member(role: String): TestSession =
        jdbc.addUser(passwords).also { jdbc.addMember(channel, it, role) }.openSession(port)

    private fun topicStatus(): String = jdbc.sql("SELECT status FROM topics WHERE id = ?").param(topic).query(String::class.java).single()

    /** 작업의 행과 명령, 감사. */
    private fun state(job: UUID): List<Any> = listOf(
        jdbc.sql("SELECT to_jsonb(j)::text FROM jobs j WHERE id = ?").param(job).query(String::class.java).single(),
        jdbc.count("outbox_events WHERE job_id = ?", job),
        jdbc.count("audit_log WHERE entity_id = ?", job),
    )

    /** 이 채널에 접수된 조사의 수. 거절한 요청은 멱등 기록도 남기지 않는다. */
    private fun assertRecorded(expected: Int) {
        assertEquals(expected, jdbc.count("jobs WHERE channel_id = ? AND type = 'TOPIC_RESEARCH'", channel))
        assertEquals(expected, jdbc.count("research_runs WHERE channel_id = ?", channel))
        assertEquals(expected, jdbc.count("outbox_events WHERE channel_id = ?", channel))
        assertEquals(expected, jdbc.count("audit_log WHERE channel_id = ? AND action = 'JOB_REQUESTED'", channel))
        assertEquals(expected, jdbc.count("idempotent_requests WHERE channel_id = ? AND operation = 'startResearchJob'", channel))
    }
}
