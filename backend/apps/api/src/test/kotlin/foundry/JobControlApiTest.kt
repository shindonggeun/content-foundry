package foundry

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.content.application.service.ScriptApprovals
import foundry.domainlayer.job.application.port.out.InboxStore
import foundry.domainlayer.job.application.port.out.JobStore
import foundry.domainlayer.job.application.port.out.OutboxStore
import foundry.domainlayer.job.application.port.out.ProductionPauseStore
import foundry.domainlayer.job.application.service.JobAcceptance
import foundry.domainlayer.job.application.service.JobCompletion
import foundry.domainlayer.job.domain.model.AcceptResult
import foundry.domainlayer.job.domain.model.AcceptedJob
import foundry.domainlayer.job.domain.model.JobCommand
import foundry.domainlayer.job.domain.model.JobStatus
import foundry.domainlayer.job.domain.model.JobType
import foundry.domainlayer.provider.adapter.out.fake.FakeProvider
import foundry.domainlayer.provider.adapter.out.fake.FakeProvider.Scenario
import foundry.domainlayer.provider.domain.model.ProviderRequest
import foundry.domainlayer.provider.domain.model.ProviderResponseLostException
import foundry.domainlayer.provider.domain.model.ResearchInput
import foundry.support.Contracts
import foundry.support.PostgresApiTest
import foundry.support.ReviewedScript
import foundry.support.TestSession
import foundry.support.TestUser
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.count
import foundry.support.errorWithoutTraceId
import foundry.support.newChannel
import foundry.support.randomKey
import foundry.support.request
import foundry.support.startDiscovery
import foundry.support.whileFailing
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.util.UUID

private const val RETRY = "retry"
private const val CANCEL = "cancel"
private const val REDISPATCH = "REDISPATCH"
private const val ABANDON = "ABANDON"
private val RECONCILABLE = listOf(JobStatus.NEEDS_RECONCILIATION, JobStatus.READY, JobStatus.FAILED)

/** 작업의 재시도, 취소, 대조 API. P1-17 의 관리자 대조와 P1-15, P1-23 의 작업 제어 부분 */
@PostgresApiTest
@Import(JobControlApiTest.EffectConfig::class)
class JobControlApiTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val transactions: TransactionTemplate,
    private val jobs: JobStore,
    private val inbox: InboxStore,
    private val approvals: ScriptApprovals,
    private val pauses: ProductionPauseStore,
    private val outbox: OutboxStore,
    private val externalEffects: ExternalEffects,
    private val beans: BeanFactory,
) {
    @TestConfiguration(proxyBeanMethods = false)
    class EffectConfig {
        @Bean
        fun externalEffects() = ExternalEffects()

        @Bean
        fun classifyExternalEffect(effects: ExternalEffects): (JobType) -> Boolean =
            { type -> effects.enabled || type.externalEffect }
    }

    class ExternalEffects {
        @Volatile var enabled = false
    }

    private lateinit var owner: TestUser
    private lateinit var session: TestSession
    private lateinit var channel: UUID

    @BeforeEach
    fun createChannel() {
        owner = jdbc.addUser(passwords, admin = true)
        session = owner.openSession(port)
        channel = newChannel(port, session)
    }

    @Test
    fun `list and detail report retry and cancel availability in each state`() {
        val jobsByStatus = JobStatus.entries.associateWith(::jobIn)
        val listed = listJobs()
        val cancellable = setOf(
            JobStatus.WAITING_DEPENDENCY, JobStatus.READY, JobStatus.RUNNING,
            JobStatus.RETRY_WAIT, JobStatus.AWAITING_INPUT, JobStatus.BLOCKED,
        )
        assertEquals(jobsByStatus.values.toSet(), listed.keys)
        jobsByStatus.forEach { (status, job) ->
            val detail = getJob(job)
            val blockedReason = if (status == JobStatus.NEEDS_RECONCILIATION) "NEEDS_RECONCILIATION" else "JOB_STATE_CONFLICT"
            assertAction(detail, RETRY, blockedReason.takeUnless { status == JobStatus.FAILED })
            assertAction(detail, CANCEL, blockedReason.takeUnless { status in cancellable })
            assertEquals(detail["actions"], listed.getValue(job)["actions"], status.name)
        }
    }

    @Test
    fun `a viewer sees denied actions and membership still limits the reads`() {
        val failed = jobIn(JobStatus.FAILED)
        val ready = jobIn(JobStatus.READY)
        val viewer = jdbc.addUser(passwords, admin = true)
        jdbc.addMember(channel, viewer, "VIEWER")
        val theirs = viewer.openSession(port)
        val listed = listJobs(theirs)
        listOf(failed, ready).forEach { job ->
            val detail = getJob(job, theirs)
            assertAction(detail, RETRY, "CHANNEL_ACCESS_DENIED")
            assertAction(detail, CANCEL, "CHANNEL_ACCESS_DENIED")
            assertEquals(detail["actions"], listed.getValue(job)["actions"])
        }
        assertError(403, "CHANNEL_ACCESS_DENIED", control(failed, RETRY, session = theirs))
        assertError(403, "CHANNEL_ACCESS_DENIED", control(ready, CANCEL, session = theirs))

        val outsider = jdbc.addUser(passwords, admin = true).openSession(port)
        newChannel(port, outsider)
        val detail = request(port, "GET", "/api/v1/jobs/$failed", *outsider.headers)
        val page = request(port, "GET", "/api/v1/channels/$channel/jobs", *outsider.headers)
        val missingJob = request(port, "GET", "/api/v1/jobs/${UUID.randomUUID()}", *outsider.headers)
        val missingChannel = request(port, "GET", "/api/v1/channels/${UUID.randomUUID()}/jobs", *outsider.headers)
        assertError(404, "RESOURCE_NOT_FOUND", detail)
        assertError(404, "RESOURCE_NOT_FOUND", page)
        assertEquals(errorWithoutTraceId(missingJob), errorWithoutTraceId(detail))
        assertEquals(errorWithoutTraceId(missingChannel), errorWithoutTraceId(page))
    }

    @Test
    fun `external effects require reconciliation for failed retries and running cancellation`() {
        externalEffects.enabled = true
        try {
            val failed = jobIn(JobStatus.FAILED)
            val running = jobIn(JobStatus.RUNNING)
            val listed = listJobs()
            val failedDetail = getJob(failed)
            assertAction(failedDetail, RETRY, "NEEDS_RECONCILIATION")
            assertAction(failedDetail, CANCEL, "JOB_STATE_CONFLICT")
            assertEquals(failedDetail["actions"], listed.getValue(failed)["actions"])
            val runningDetail = getJob(running)
            assertAction(runningDetail, CANCEL, null)
            assertEquals(runningDetail["actions"], listed.getValue(running)["actions"])
            assertError(409, "JOB_STATE_CONFLICT", control(failed, RETRY))
            assertAccepted(running, "NEEDS_RECONCILIATION", control(running, CANCEL))
            val cancelled = getJob(running)
            assertAction(cancelled, RETRY, "NEEDS_RECONCILIATION")
            assertAction(cancelled, CANCEL, "NEEDS_RECONCILIATION")
        } finally {
            externalEffects.enabled = false
        }
    }

    @ParameterizedTest
    @CsvSource("retry, FAILED", "cancel, READY")
    fun `a command rechecks state after an allowed action was read`(action: String, status: JobStatus) {
        val job = jobIn(status)
        assertAction(getJob(job), action, null)
        jdbc.sql("UPDATE jobs SET status = 'SUCCEEDED' WHERE id = ?").param(job).update()
        val before = state(job)
        assertError(409, "JOB_STATE_CONFLICT", control(job, action))
        assertEquals(before, state(job))
        assertAction(getJob(job), action, "JOB_STATE_CONFLICT")
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `archiving a channel or content disables retry until restored`(archiveContent: Boolean) {
        val channelJob = jobIn(JobStatus.FAILED)
        val script = ReviewedScript(beans, Actor(owner.id, owner.loginId, admin = false), channel)
        val revision = script.edit()
        val contentJob = script.start(revision, script.decide(revision)).id
        jdbc.sql("UPDATE jobs SET status = 'FAILED' WHERE id = ?").param(contentJob).update()
        val path = if (archiveContent) "/api/v1/contents/${script.content}/archive" else "/api/v1/channels/$channel/archive"
        val jobs = listOf(channelJob, contentJob)
        jobs.forEach { assertAction(getJob(it), RETRY, null) }

        val archived = request(port, "PUT", path, *session.headers)
        assertEquals(204, archived.statusCode(), archived.body())
        val listed = listJobs()
        for (job in jobs) {
            val detail = getJob(job)
            val blocked = job == contentJob || !archiveContent
            assertAction(detail, RETRY, "TARGET_ARCHIVED".takeIf { blocked })
            assertEquals(detail["actions"], listed.getValue(job)["actions"])
            if (blocked) {
                val before = state(job)
                assertError(409, "CONTENT_STATE_CONFLICT", control(job, RETRY))
                assertEquals(before, state(job))
            }
        }

        val restored = request(port, "DELETE", path, *session.headers)
        assertEquals(204, restored.statusCode(), restored.body())
        val restoredList = listJobs()
        jobs.forEach {
            assertAction(getJob(it), RETRY, null)
            assertAction(restoredList.getValue(it), RETRY, null)
        }
        assertAccepted(contentJob, "READY", control(contentJob, RETRY))
    }

    /** 적지 않은 상태는 모두 409 이고 아무것도 바꾸지 않는다. */
    @ParameterizedTest
    @CsvSource(
        "retry, READY, FAILED",
        "cancel, CANCELLED, WAITING_DEPENDENCY;READY;RUNNING;RETRY_WAIT;AWAITING_INPUT;BLOCKED",
        "REDISPATCH, READY, NEEDS_RECONCILIATION;READY",
        "ABANDON, CANCELLED, NEEDS_RECONCILIATION",
    )
    fun `each action works only from the states it is meant for`(action: String, end: String, allowed: String) {
        val from = allowed.split(";").map(JobStatus::valueOf)
        JobStatus.entries.forEach { status ->
            val job = jobIn(status)
            val before = state(job)
            val response = control(job, action, seen = status.takeIf { it in RECONCILABLE } ?: JobStatus.READY)
            if (status in from) {
                assertAccepted(job, end, response)
                assertApplied(job, action, status, end)
            } else {
                assertError(409, "JOB_STATE_CONFLICT", response)
                assertEquals(before, state(job), "$status")
            }
        }
    }

    /** 확인한 뒤에 작업이 움직였으면 그 확인은 지금 작업의 것이 아니다. */
    @ParameterizedTest
    @ValueSource(strings = [REDISPATCH, ABANDON])
    fun `a decision about another generation or status is refused`(resolution: String) {
        val job = jobIn(JobStatus.NEEDS_RECONCILIATION)
        jdbc.sql("UPDATE jobs SET dispatch_generation = 3 WHERE id = ?").param(job).update()
        val before = state(job)
        listOf(1, 2, 4).forEach { assertError(409, "JOB_STATE_CONFLICT", control(job, resolution, generation = it)) }
        listOf(JobStatus.READY, JobStatus.FAILED)
            .forEach { assertError(409, "JOB_STATE_CONFLICT", control(job, resolution, generation = 3, seen = it)) }
        assertEquals(before, state(job))
        assertAccepted(job, if (resolution == ABANDON) "CANCELLED" else "READY", control(job, resolution, generation = 3))
    }

    /** P1-15. 멤버가 아니면 없는 작업과 구분할 수 없고, 멤버면 역할이 정한다. 권한을 상태보다 먼저 본다. */
    @ParameterizedTest
    @CsvSource(
        "VIEWER, 403, 403", "REVIEWER, 202, 403", "EDITOR, 202, 403", "OWNER, 202, 202", ", 404, 404",
    )
    fun `role decides who controls a job`(role: String?, control: Int, reconcile: Int) {
        val user = jdbc.addUser(passwords, admin = true)
        if (role != null) jdbc.addMember(channel, user, role)
        val theirs = user.openSession(port)
        val expected = mapOf(
            RETRY to JobStatus.FAILED, CANCEL to JobStatus.READY,
            REDISPATCH to JobStatus.READY, ABANDON to JobStatus.NEEDS_RECONCILIATION,
        )
        expected.forEach { (action, status) ->
            val job = jobIn(status)
            val before = state(job)
            val response = control(job, action, seen = status, session = theirs)
            when (if (action == RETRY || action == CANCEL) control else reconcile) {
                202 -> assertEquals(202, response.statusCode(), response.body())
                403 -> assertError(403, "CHANNEL_ACCESS_DENIED", response).also { assertEquals(before, state(job)) }
                else -> {
                    assertError(404, "RESOURCE_NOT_FOUND", response)
                    assertEquals(errorWithoutTraceId(control(UUID.randomUUID(), action, session = theirs)), errorWithoutTraceId(response))
                    assertEquals(before, state(job))
                }
            }
        }
    }

    @ParameterizedTest
    @CsvSource("retry, FAILED", "cancel, READY", "REDISPATCH, READY", "ABANDON, NEEDS_RECONCILIATION")
    fun `the same key applies the action once`(action: String, status: JobStatus) {
        val job = jobIn(status)
        val key = randomKey()
        val first = control(job, action, key = key, seen = status)
        assertEquals(202, first.statusCode(), first.body())
        // 그 뒤에 상태가 바뀌어도 처음 응답을 돌려준다
        jdbc.sql("UPDATE jobs SET status = 'SUCCEEDED' WHERE id = ?").param(job).update()
        val after = state(job)
        val again = control(job, action, key = key, seen = status)
        assertEquals(listOf(202, first.body()), listOf(again.statusCode(), again.body()))
        assertEquals(first.headers().firstValue("Location"), again.headers().firstValue("Location"))
        assertEquals(after, state(job))
        assertError(409, "IDEMPOTENCY_CONFLICT", control(jobIn(status), action, key = key, seen = status))
    }

    /** 저장한 응답도 지금 권한이 있어야 돌려준다. */
    @ParameterizedTest
    @CsvSource(
        "retry, FAILED, EDITOR, VIEWER", "cancel, READY, EDITOR, VIEWER",
        "REDISPATCH, READY, OWNER, REVIEWER", "ABANDON, NEEDS_RECONCILIATION, OWNER, EDITOR",
    )
    fun `the stored response is not for a member who lost the role`(action: String, status: JobStatus, role: String, demoted: String) {
        val user = jdbc.addUser(passwords)
        jdbc.addMember(channel, user, role)
        val theirs = user.openSession(port)
        val job = jobIn(status)
        val key = randomKey()
        assertEquals(202, control(job, action, key = key, seen = status, session = theirs).statusCode())
        jdbc.sql("UPDATE channel_members SET role = ? WHERE channel_id = ? AND user_id = ?")
            .params(demoted, channel, user.id).update()
        val before = state(job)
        assertError(403, "CHANNEL_ACCESS_DENIED", control(job, action, key = key, seen = status, session = theirs))
        assertEquals(before, state(job))
    }

    @Test
    fun `the same key with another decision is a conflict`() {
        val job = jobIn(JobStatus.NEEDS_RECONCILIATION)
        val key = randomKey()
        assertAccepted(job, "CANCELLED", control(job, ABANDON, key = key))
        assertError(409, "IDEMPOTENCY_CONFLICT", control(job, REDISPATCH, key = key))
        assertError(409, "IDEMPOTENCY_CONFLICT", control(job, ABANDON, key = key, generation = 2))
        assertError(409, "IDEMPOTENCY_CONFLICT", control(job, ABANDON, key = key, seen = JobStatus.READY))
        // 동작마다 키를 따로 센다
        assertError(409, "JOB_STATE_CONFLICT", control(job, CANCEL, key = key))
    }

    /** P1-23 */
    @ParameterizedTest
    @CsvSource(
        "retry, FAILED, UPDATE, jobs, id",
        "retry, FAILED, INSERT, outbox_events, job_id",
        "retry, FAILED, INSERT, audit_log, entity_id",
        "cancel, RUNNING, UPDATE, job_attempts, job_id",
        "cancel, RUNNING, INSERT, audit_log, entity_id",
        "REDISPATCH, NEEDS_RECONCILIATION, INSERT, outbox_events, job_id",
        "ABANDON, NEEDS_RECONCILIATION, INSERT, audit_log, entity_id",
    )
    fun `failure of any write leaves nothing and the key can be reused`(
        action: String, status: JobStatus, event: String, table: String, column: String,
    ) {
        val job = jobIn(status)
        val before = state(job)
        val key = randomKey()
        jdbc.whileFailing(event, table, "NEW.$column = '$job'") {
            assertError(500, "INTERNAL_ERROR", control(job, action, key = key, seen = status))
        }
        assertEquals(before, state(job))
        assertEquals(202, control(job, action, key = key, seen = status).statusCode())
    }

    /** 응답을 저장하는 마지막 쓰기가 실패해도 작업은 그대로다. */
    @Test
    fun `failure to store the response leaves the job as it was`() {
        val job = jobIn(JobStatus.READY)
        val before = state(job)
        jdbc.whileFailing("UPDATE", "idempotent_requests", "NEW.channel_id = '$channel'") {
            assertError(500, "INTERNAL_ERROR", control(job, CANCEL))
        }
        assertEquals(before, state(job))
    }

    /** 본문은 읽지 않으므로 해시에도 들어가지 않는다. */
    @ParameterizedTest
    @CsvSource("retry, FAILED", "cancel, READY")
    fun `actions without a body ignore it`(action: String, status: JobStatus) {
        val job = jobIn(status)
        val headers = arrayOf(*session.headers, "Idempotency-Key", randomKey())
        val path = "/api/v1/jobs/$job/$action"
        val first = request(port, "POST", path, *headers, body = "not json", contentType = "text/plain")
        assertEquals(202, first.statusCode(), first.body())
        assertEquals(first.body(), request(port, "POST", path, *headers).body())
    }

    @Test
    fun `job shows the generation that a decision needs`() {
        val job = jobIn(JobStatus.NEEDS_RECONCILIATION)
        assertEquals(1, getJob(job)["dispatchGeneration"].asInt())
        control(job, REDISPATCH)
        assertEquals(2, getJob(job)["dispatchGeneration"].asInt())
        control(job, CANCEL)
        val cancelled = getJob(job)
        assertEquals(listOf("CANCELLED", 2), listOf(cancelled["status"].asString(), cancelled["dispatchGeneration"].asInt()))
    }

    /**
     * P1-17. 응답을 잃은 요청은 OWNER 가 공급사 기록을 확인한 뒤에만 이어 간다.
     * [accepted] 는 응답만 잃었는지, 요청이 닿지도 않았는지다.
     */
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a lost response is resolved only by the owner`(accepted: Boolean) {
        val provider = FakeProvider(if (accepted) Scenario.LOSE_RESPONSE else Scenario.LOSE_REQUEST)
        val job = UUID.fromString(Contracts.json.readTree(startDiscovery(port, session, channel).body())["jobId"].asString())
        submit(provider, accept(job, generation = 1))
        assertEquals("NEEDS_RECONCILIATION", getJob(job)["status"].asString())

        val before = state(job)
        assertError(409, "JOB_STATE_CONFLICT", control(job, RETRY))
        assertError(409, "JOB_STATE_CONFLICT", control(job, CANCEL))
        // 접수를 보고 명령이 사라졌다고 판단한 사이에 실행된 것이다
        assertError(409, "JOB_STATE_CONFLICT", control(job, REDISPATCH, seen = JobStatus.READY))
        val editor = jdbc.addUser(passwords).also { jdbc.addMember(channel, it, "EDITOR") }.openSession(port)
        listOf(REDISPATCH, ABANDON).forEach { assertError(403, "CHANNEL_ACCESS_DENIED", control(job, it, session = editor)) }
        assertEquals(before, state(job))
        assertEquals(accepted, provider.find("$job:1") != null)

        if (accepted) {
            assertAccepted(job, "CANCELLED", control(job, ABANDON))
            assertEquals(1, commands(job))
        } else {
            assertAccepted(job, "READY", control(job, REDISPATCH))
            submit(provider, accept(job, generation = 2))
            assertEquals(1, provider.submitCount("$job:2"))
        }
        assertEquals(1, provider.submitCount("$job:1"))
    }

    /** 외부에 요청을 보내는 handler 가 응답을 잃고 던진 예외까지. */
    private fun submit(provider: FakeProvider, job: AcceptedJob) {
        val input = ResearchInput(topicId = UUID.randomUUID(), researchRevision = 1, question = "질문")
        val prepared = provider.prepare(ProviderRequest("${job.id}:${job.generation}", input, Instant.now()))
        val lost = assertThrows(ProviderResponseLostException::class.java) { provider.submit(prepared) }
        val completion = JobCompletion(jobs, outbox, Duration.ofMinutes(1)) { true }
        assertEquals(JobStatus.NEEDS_RECONCILIATION, transactions.execute { completion.fail(job, lost) })
    }

    private fun accept(job: UUID, generation: Int): AcceptedJob {
        val acceptance = JobAcceptance(jobs, inbox, approvals, pauses, "test-worker", Duration.ofMinutes(1))
        val command = JobCommand(UUID.randomUUID(), "trace", channel, 0, job, generation, JobType.DISCOVERY_RUN)
        return (transactions.execute { acceptance.accept(command) } as AcceptResult.Accepted).job
    }

    /** 접수한 작업을 [status] 로 바꾼다. RUNNING 이면 lease 와 열린 시도도 있다. */
    private fun jobIn(status: JobStatus): UUID {
        val started = startDiscovery(port, session, channel)
        val job = UUID.fromString(Contracts.json.readTree(started.body())["jobId"].asString())
        if (status == JobStatus.RUNNING) accept(job, generation = 1)
        else jdbc.sql("UPDATE jobs SET status = ? WHERE id = ?").params(status.name, job).update()
        return job
    }

    private fun control(
        job: UUID,
        action: String,
        key: String = randomKey(),
        generation: Int = 1,
        seen: JobStatus = JobStatus.NEEDS_RECONCILIATION,
        session: TestSession = this.session,
    ): HttpResponse<String> {
        val headers = arrayOf(*session.headers, "Idempotency-Key", key)
        if (action == RETRY || action == CANCEL) return request(port, "POST", "/api/v1/jobs/$job/$action", *headers)
        val body = Contracts.json.createObjectNode().put("resolution", action).put("status", "$seen").put("dispatchGeneration", generation)
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema("JobReconcile"), body))
        return request(port, "POST", "/api/v1/jobs/$job/reconcile", *headers, body = "$body")
    }

    private fun assertAccepted(job: UUID, status: String, response: HttpResponse<String>) {
        assertEquals(202, response.statusCode(), response.body())
        val body = Contracts.json.readTree(response.body())
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema("JobAccepted"), body))
        val url = "/api/v1/jobs/$job"
        assertEquals(listOf("$job", status, url), listOf("jobId", "status", "statusUrl").map { body[it].asString() })
        assertEquals(url, response.headers().firstValue("Location").orElse(null))
        assertEquals(status, getJob(job)["status"].asString())
    }

    /** 다시 실행하는 동작만 generation 을 올리고 명령을 낸다. 감사는 사람마다 한 번이고, 결과 이벤트는 없다. */
    private fun assertApplied(job: UUID, action: String, from: JobStatus, to: String) {
        val dispatched = action == RETRY || action == REDISPATCH
        val generation = if (dispatched) 2 else 1
        val row = row("SELECT to_jsonb(j) FROM jobs j WHERE id = ?", job)
        assertEquals(generation, row["dispatch_generation"].asInt())
        assertEquals(generation, commands(job))
        assertEquals(0, jdbc.count("outbox_events WHERE job_id = ? AND event_type <> 'DISCOVERY_RUN_REQUESTED'", job))
        assertEquals(0, jdbc.count("job_attempts WHERE job_id = ? AND ended_at IS NULL", job))
        if (dispatched) {
            val event = row("SELECT envelope FROM outbox_events WHERE job_id = ? AND dispatch_generation = 2", job)
            val schema = Contracts.schema("kafka/event-envelope-v1.schema.json")
            assertEquals(emptySet<String>(), Contracts.violations(schema, event))
        }
        val (name, details) = when (action) {
            RETRY -> "JOB_RETRIED" to mapOf("from" to "$from", "generation" to "2")
            CANCEL -> "JOB_CANCELLED" to mapOf("from" to "$from", "to" to to, "generation" to "1")
            else -> "JOB_RECONCILED" to mapOf("resolution" to action, "from" to "$from", "generation" to "$generation")
        }
        val audit = row("SELECT to_jsonb(a) FROM audit_log a WHERE entity_id = ? AND action <> 'JOB_REQUESTED'", job)
        assertEquals(
            listOf(name, "JOB", "${owner.id}", "$channel"),
            listOf("action", "entity_type", "actor_id", "channel_id").map { audit[it].asString() },
        )
        assertEquals(details, audit["safe_details"].properties().associate { it.key to it.value.asString() })
        assertNotEquals(row["trace_id"].asString(), audit["trace_id"].asString(), "감사에는 이 요청의 추적 ID 를 적는다")
    }

    private fun commands(job: UUID) = jdbc.count("outbox_events WHERE job_id = ? AND event_type = 'DISCOVERY_RUN_REQUESTED'", job)

    private fun assertAction(job: JsonNode, action: String, reason: String?) {
        val availability = job["actions"][action]
        assertEquals(reason == null, availability["allowed"].asBoolean(), job.toString())
        if (reason == null) assertTrue(availability["reasonCode"].isNull, job.toString())
        else assertEquals(reason, availability["reasonCode"].asString(), job.toString())
    }

    private fun listJobs(session: TestSession = this.session): Map<UUID, JsonNode> {
        val response = request(port, "GET", "/api/v1/channels/$channel/jobs", *session.headers)
        assertEquals(200, response.statusCode(), response.body())
        val body = Contracts.json.readTree(response.body())
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema("JobPage"), body))
        return body["items"].values().associateBy { UUID.fromString(it["jobId"].asString()) }
    }

    private fun getJob(job: UUID, session: TestSession = this.session): JsonNode {
        val response = request(port, "GET", "/api/v1/jobs/$job", *session.headers)
        assertEquals(200, response.statusCode(), response.body())
        val body = Contracts.json.readTree(response.body())
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema("Job"), body))
        assertTrue(body["dispatchGeneration"].isInt)
        return body
    }

    /** 동작이 바꿀 수 있는 모든 것. */
    private fun state(job: UUID): List<Any> = listOf(
        row("SELECT to_jsonb(j) FROM jobs j WHERE id = ?", job),
        row("SELECT coalesce(jsonb_agg(a ORDER BY attempt_no), '[]') FROM job_attempts a WHERE job_id = ?", job),
        commands(job),
        jdbc.count("audit_log WHERE entity_id = ?", job),
        jdbc.count("idempotent_requests WHERE channel_id = ? AND operation <> 'startDiscoveryRun'", channel),
    )

    private fun row(sql: String, job: UUID): JsonNode =
        Contracts.json.readTree(jdbc.sql(sql).param(job).query(String::class.java).single())
}
