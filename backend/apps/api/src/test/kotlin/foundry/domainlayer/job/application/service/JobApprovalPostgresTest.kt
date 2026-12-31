package foundry.domainlayer.job.application.service

import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.ClaimEntry
import foundry.domainlayer.content.domain.model.ClaimPlace
import foundry.domainlayer.content.domain.model.ClaimTarget
import foundry.domainlayer.content.domain.model.RevisionSummary
import foundry.domainlayer.content.domain.model.scriptSubjectHash
import foundry.domainlayer.job.domain.model.AcceptResult
import foundry.domainlayer.job.domain.model.AcceptedJob
import foundry.domainlayer.job.domain.model.IgnoreReason
import foundry.domainlayer.job.domain.model.Job
import foundry.domainlayer.job.domain.model.JobStatus
import foundry.domainlayer.job.domain.model.PermanentJobException
import foundry.domainlayer.job.domain.model.RetryableJobException
import foundry.global.hash.stableHash
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.StoredResponse
import foundry.support.Contracts
import foundry.support.ReviewedScript
import foundry.support.Workflow
import foundry.support.WorkflowSettings
import foundry.support.WorkflowTest
import foundry.support.count
import foundry.support.insertDecision
import foundry.support.randomKey
import foundry.support.whileFailing
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.ApplicationContext
import org.springframework.dao.DataAccessException
import org.springframework.dao.DuplicateKeyException
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** P1-14. 승인한 대본의 작업은 그 승인이 유효한 동안에만 실행한다. Kafka 까지 이은 것은 JobCommandKafkaTest 에 있다. */
@WorkflowTest
class JobApprovalPostgresTest @Autowired constructor(
    private val workflow: Workflow,
    private val acceptance: JobAcceptance,
    private val completion: JobCompletion,
    private val recovery: JobRecovery,
    private val join: JobJoin,
    private val service: JobService,
    private val beans: ApplicationContext,
) {
    private lateinit var script: ReviewedScript
    private lateinit var revision: RevisionSummary

    /** 승인이 유효하지 않게 되는 길. */
    enum class Stale { NEW_REVISION, CLAIMS_LINKED, LATER_REJECTION, LATER_APPROVAL, OTHER_VOICE }

    /** 앞의 실행이 끝난 뒤 새 명령이 나오는 길. [attempts] 는 그때까지의 시도다. */
    enum class Redispatch(val attempts: Int) { RETRY_SCAN(1), RECLAIM(1), JOIN(0), PERSON(1) }

    @BeforeEach
    fun createScript() {
        workflow.reset()
        script = ReviewedScript(beans, workflow.actor, workflow.channel)
        revision = script.edit()
    }

    @Test
    fun `a job runs while its approval is effective`() {
        val approval = script.decide(revision)
        val job = script.start(revision, approval)
        val accepted = accept(job)
        assertEquals("$approval", accepted.input["scriptApprovalId"])
        assertEquals("RUNNING", workflow.status(job))
        assertEquals(mapOf(workflow.eventId(job) to "ACCEPTED"), workflow.inbox())
        assertEquals(true, completion.succeed(accepted))
    }

    @ParameterizedTest
    @EnumSource(Stale::class)
    fun `an approval that ended after the job was made blocks it`(stale: Stale) {
        val job = script.start(revision, script.decide(revision))
        stale.happen()
        assertBlocked(job)
    }

    /** worker 도 근거 승인까지 본다. 근거 승인이 무효가 되는 길은 ScriptEvidencePostgresTest 에 있다. */
    @Test
    fun `a job of a linked script runs while its evidence approval is effective`() {
        val linked = script.link(ClaimEntry(ClaimPlace(ClaimTarget.TITLE), script.research(1).first()))
        script.decideEvidence()
        val approval = script.decide(linked)
        val (running, waiting) = List(2) { script.start(linked, approval) }
        accept(running)
        script.decideEvidence(ApprovalDecision.REJECT)
        assertBlocked(waiting)
        assertEquals("RUNNING", workflow.status(running))
    }

    /** 무시한 기록만 남으면 같은 명령을 다시 받아도 작업이 READY 로 멈춰 있다. */
    @Test
    fun `a job that could not be blocked is judged again`() {
        val job = script.start(revision, script.decide(revision))
        Stale.NEW_REVISION.happen()
        workflow.jdbc.whileFailing("UPDATE", "jobs", "NEW.id = '${job.id}'") {
            assertThrows(DataAccessException::class.java) { acceptance.accept(workflow.command(job)) }
        }
        assertEquals("READY" to emptyMap<UUID, String>(), workflow.status(job) to workflow.inbox())
        assertBlocked(job)
    }

    /** 만드는 쪽이 확인하지 않고 넣은 작업도 실행하지 않는다. */
    @Test
    fun `a job made with a rejection is blocked`() =
        assertBlocked(script.start(revision, script.decide(revision, ApprovalDecision.REJECT)))

    @Test
    fun `a job made with an approval of another hash is blocked`() =
        assertBlocked(script.start(revision, insertDecision(no = 1, hash = stableHash("다른 내용"))))

    /** 만들 때와 첫 실행만이 아니라, 다시 나온 명령도 수락할 때 본다. */
    @ParameterizedTest
    @EnumSource(Redispatch::class)
    fun `a command that comes out again is blocked too`(redispatch: Redispatch) {
        val job = script.start(revision, script.decide(revision))
        when (redispatch) {
            Redispatch.RETRY_SCAN -> {
                completion.fail(accept(job), RetryableJobException("TEMPORARY"))
                Stale.NEW_REVISION.happen()
                workflow.makeDue(job)
                assertEquals(listOf(job.id), recovery.releaseDueRetries().map { it.id })
            }
            Redispatch.RECLAIM -> {
                accept(job)
                Stale.NEW_REVISION.happen()
                workflow.expireLease(job)
                assertEquals(listOf(job.id), recovery.reclaimExpired().map { it.id })
            }
            Redispatch.JOIN -> {
                // 접수할 때 나간 명령은 남아 있지만 결합이 새 명령을 낸다
                workflow.jdbc.sql("DELETE FROM outbox_events WHERE job_id = ?").param(job.id).update()
                val before = workflow.startRun().also { waitFor(job, it) }
                Stale.NEW_REVISION.happen()
                join.handle(succeed(before))
            }
            Redispatch.PERSON -> {
                completion.fail(accept(job), PermanentJobException("BROKEN"))
                Stale.NEW_REVISION.happen()
                control("retryJob") { service.retry(workflow.actor, job.id, it, "trace") { StoredResponse(202, "{}") } }
            }
        }
        assertEquals("READY", workflow.status(job))
        assertBlocked(job, generation = workflow.commands(job).last().generation, attempts = redispatch.attempts)
    }

    /** 앞의 승인은 다시 유효해지지 않는다. 다시 승인하면 새 작업을 만들고, 막힌 작업은 취소로만 닫는다. */
    @Test
    fun `a blocked job can only be cancelled and a new approval makes another job`() {
        val job = script.start(revision, script.decide(revision), input = emptyMap())
        Stale.LATER_REJECTION.happen()
        assertBlocked(job)
        val refused = listOf<(IdempotentRequest) -> Unit>(
            { service.retry(workflow.actor, job.id, it, "trace", ::responded) },
            { reconcile(job, Resolution.REDISPATCH, it) },
            { reconcile(job, Resolution.ABANDON, it) },
        )
        refused.forEach { assertThrows(JobStateConflictException::class.java) { control("control", it) } }
        assertEquals("BLOCKED", workflow.status(job))

        val approval = script.decide(revision)
        val again = script.start(revision, approval, input = emptyMap())
        assertThrows(DuplicateKeyException::class.java) { script.start(revision, approval, input = emptyMap()) }
        accept(again)
        assertBlockedRow(job, attempts = 0)
        control("cancelJob") { service.cancel(workflow.actor, job.id, it, "trace", ::responded) }
        assertEquals("CANCELLED", workflow.status(job))
    }

    /** 결과 이벤트가 없으므로 결합도 결합 스캔도 열지 않는다. 사람이 취소한다. */
    @Test
    fun `a job waiting for a blocked one keeps waiting`() {
        val job = script.start(revision, script.decide(revision))
        val waiting = workflow.startRun().also { waitFor(it, job) }
        Stale.NEW_REVISION.happen()
        assertBlocked(job)
        workflow.change(job, "updated_at = clock_timestamp() - INTERVAL '1 day'")
        assertEquals(emptyList<Job>(), recovery.releaseWaiting())
        assertEquals("WAITING_DEPENDENCY", workflow.status(waiting))
    }

    /** 작업을 잠근 채 콘텐츠를 기다리면, 콘텐츠를 잠그고 작업을 만드는 쪽과 서로 기다리게 된다. */
    @Test
    fun `accepting does not wait for a content that is being edited`() {
        val job = script.start(revision, script.decide(revision))
        val (url, user, password) = WorkflowSettings.database.map { it.substringAfter('=') }
        DriverManager.getConnection(url, user, password).use { editor ->
            editor.autoCommit = false
            editor.createStatement().use { it.execute("SELECT 1 FROM contents WHERE id = '${script.content}' FOR UPDATE") }
            val accepted = CompletableFuture.supplyAsync { acceptance.accept(workflow.command(job)) }.get(5, TimeUnit.SECONDS)
            assertEquals(AcceptResult.Accepted::class, accepted::class)
            editor.rollback()
        }
    }

    /** 명령과 결과의 봉투는 콘텐츠를 가리키고, 결과의 key 는 콘텐츠다. */
    @Test
    fun `events of a job on a revision name its content`() {
        val job = script.start(revision, script.decide(revision))
        val accepted = accept(job)
        completion.succeed(accepted)
        val events = listOf(workflow.eventId(job) to "${job.id}", workflow.resultId(job) to "${script.content}")
        events.forEach { (eventId, key) ->
            val envelope = Contracts.json.readTree(workflow.envelope(eventId))
            val schema = Contracts.schema("kafka/event-envelope-v1.schema.json")
            assertEquals(emptySet<String>(), Contracts.violations(schema, envelope))
            val expected = mapOf(
                "aggregateType" to "CONTENT", "aggregateId" to "${script.content}", "contentId" to "${script.content}",
                "revisionId" to "${revision.id}", "channelId" to "${workflow.channel}", "subjectVersion" to "1",
            )
            assertEquals(expected, expected.mapValues { (name, _) -> envelope[name].asString() })
            assertEquals(1, workflow.jdbc.count("outbox_events WHERE event_id = ? AND partition_key = ?", eventId, key))
        }
    }

    private fun Stale.happen() {
        when (this) {
            Stale.NEW_REVISION -> script.edit()
            // 근거는 승인해 두어 연결을 바꾼 것만 남긴다
            Stale.CLAIMS_LINKED -> {
                script.link(ClaimEntry(ClaimPlace(ClaimTarget.TITLE), script.research(1).first()))
                script.decideEvidence()
            }
            // 상태를 옮기지 않고 결정만 더한다
            Stale.LATER_REJECTION -> insertDecision(no = 2, decision = "REJECT")
            Stale.LATER_APPROVAL -> insertDecision(no = 2)
            // P3-36
            Stale.OTHER_VOICE -> script.reapproveWithOtherVoice(revision)
        }
    }

    private fun insertDecision(no: Int, decision: String = "APPROVE", hash: String? = null): UUID =
        workflow.jdbc.insertDecision(
            workflow.channel, revision.id, revision.revisionNo,
            hash ?: scriptSubjectHash(revision, evidenceApprovalId = null), no, decision,
            workflow.actor.userId,
        )

    private fun accept(job: Job): AcceptedJob =
        (acceptance.accept(workflow.command(job)) as AcceptResult.Accepted).job

    private fun succeed(job: Job): WorkflowEvent {
        completion.succeed(accept(job))
        return WorkflowEvent(workflow.resultId(job), "JOB_SUCCEEDED", job.traceId, job.channelId, job.id)
    }

    /** 운영의 fan-out 이 생기기 전이라 테스트가 만든다. */
    private fun waitFor(job: Job, dependency: Job) {
        workflow.change(job, "status = 'WAITING_DEPENDENCY'")
        workflow.jdbc.sql("INSERT INTO job_dependencies (channel_id, job_id, depends_on_job_id) VALUES (?, ?, ?)")
            .params(workflow.channel, job.id, dependency.id).update()
    }

    private fun reconcile(job: Job, resolution: Resolution, request: IdempotentRequest) {
        service.reconcile(workflow.actor, job.id, resolution, JobStatus.READY, 1, request, "trace", ::responded)
    }

    private fun responded(job: Job) = StoredResponse(202, "{}")

    private fun control(operation: String, action: (IdempotentRequest) -> Unit) =
        action(IdempotentRequest(operation, randomKey(), stableHash("test")))

    /** 마지막 명령을 두 번 받아도 한 번만 막고, 막은 것은 시도도 결과 이벤트도 남기지 않는다. */
    private fun assertBlocked(job: Job, generation: Int = 1, attempts: Int = 0) {
        val command = workflow.command(job, generation)
        val events = workflow.outbox(job)
        assertEquals(AcceptResult.Ignored(IgnoreReason.APPROVAL_STALE), acceptance.accept(command))
        val blocked = assertBlockedRow(job, attempts)
        assertEquals(AcceptResult.Duplicate, acceptance.accept(command))
        // relay 가 두 번 보낸 것이 아니라 다른 이벤트여도 상태가 막는다
        val another = command.copy(eventId = UUID.randomUUID())
        assertNotEquals(AcceptResult.Accepted::class, acceptance.accept(another)::class)
        assertEquals(blocked, workflow.jobRow(job))
        assertEquals("APPROVAL_STALE", workflow.inbox()[command.eventId])
        assertEquals(events, workflow.outbox(job))
    }

    private fun assertBlockedRow(job: Job, attempts: Int) = workflow.jobRow(job).also { row ->
        assertEquals(listOf("BLOCKED", "APPROVAL_STALE"), listOf("status", "last_error_code").map { row[it].asString() })
        assertEquals(listOf(true, true), listOf("lease_token", "lease_until").map { row[it].isNull })
        assertEquals(attempts, row["attempt"].asInt())
        assertEquals(attempts, workflow.attempts(job))
    }
}
