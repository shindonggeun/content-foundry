package foundry.domainlayer.job.application.service

import foundry.domainlayer.job.application.port.out.ProductionPauseStore
import foundry.domainlayer.job.domain.model.AcceptResult
import foundry.domainlayer.job.domain.model.IgnoreReason
import foundry.domainlayer.job.domain.model.JobCommand
import foundry.domainlayer.job.domain.model.JobStatus
import foundry.domainlayer.job.domain.model.JobType
import foundry.domainlayer.job.domain.model.LockedJob
import foundry.domainlayer.job.domain.model.ProductionPause
import foundry.domainlayer.job.domain.model.ProductionPausePolicy
import foundry.domainlayer.job.domain.model.ProductionStep
import foundry.global.hash.stableHash
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.StoredResponse
import foundry.support.Workflow
import foundry.support.WorkflowTest
import foundry.support.count
import foundry.support.randomKey
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import java.util.UUID

class ProductionPauseAcceptanceTest {
    @Test
    fun `only global and matching channel pauses block a start without a selected provider`() {
        val channel = UUID.randomUUID()
        val other = UUID.randomUUID()
        val local = ProductionPause.Channel(channel)
        val independent = setOf(ProductionPause.Provider("FAKE"), ProductionPause.Publication)
        ProductionPausePolicy(independent).requireJobStart(channel)
        val paused = ProductionPausePolicy(independent + local)
        paused.requireJobStart(other)
        assertThrows(JobStateConflictException::class.java) { paused.requireJobStart(channel) }
        val global = ProductionPausePolicy(setOf(ProductionPause.Global))
        assertThrows(JobStateConflictException::class.java) { global.requireJobStart(other) }
    }

    /** 명령에는 공급사가 없어 보류는 공급사의 정지를 보지 않는다. 그 정지는 제출 직전에 막는다. */
    @Test
    fun `a paused provider blocks only the request that already chose it`() {
        val channel = UUID.randomUUID()
        val fake = ProductionPause.Provider("FAKE")
        val paused = ProductionPausePolicy(setOf(fake))
        assertThrows(JobStateConflictException::class.java) { paused.requireJobStart(channel, fake) }
        paused.requireJobStart(channel, ProductionPause.Provider("OTHER"))
        assertEquals(false, paused.blocksJobStart(channel))
    }

    @Test
    fun `an empty pause list cannot make finished or unresolved jobs eligible again`() {
        val channel = UUID.randomUUID()
        val command = JobCommand(UUID.randomUUID(), "trace", channel, 1, UUID.randomUUID(), 2, JobType.DISCOVERY_RUN)
        val ready = LockedJob(channel, command.type, 1, JobStatus.READY, 2, 1, 3, true, null)
        val resumed = ProductionPausePolicy(emptySet())
        assertEquals(true, resumed.blockers(channel, ProductionStep.Start()).isEmpty())
        fun reason(job: LockedJob) = decide(command, job) { _, _ -> error("채널 작업에는 승인이 없습니다") }
        assertEquals(null, reason(ready))
        assertEquals(IgnoreReason.STALE_GENERATION, reason(ready.copy(generation = 3)))
        JobStatus.entries.filterNot { it == JobStatus.READY }.forEach {
            assertEquals(IgnoreReason.JOB_NOT_READY, reason(ready.copy(status = it)), it.name)
        }
    }
}

/** 전체와 채널 정지가 겹치면 둘 다 해제해야 새 작업을 만든다. 완료된 요청은 원래 응답을 돌려준다. */
@WorkflowTest
class ProductionPauseReplayPostgresTest @Autowired constructor(
    private val workflow: Workflow,
    private val service: JobService,
    private val acceptance: JobAcceptance,
    private val completion: JobCompletion,
    private val pauses: ProductionPauseStore,
) {
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `only a fresh request after the last pause is lifted creates a job and command`(globalFirst: Boolean) {
        workflow.reset()
        val channel = workflow.channel
        val local = ProductionPause.Channel(channel)
        val first = if (globalFirst) ProductionPause.Global else local
        val last = if (globalFirst) local else ProductionPause.Global
        val original = randomKey()
        val fresh = randomKey()

        fun start(key: String) = service.startDiscoveryRun(
            workflow.actor, channel, IdempotentRequest("startDiscoveryRun", key, stableHash("test")), "pause-replay",
        ) { StoredResponse(202, it.id.toString()) }

        fun assertRows(jobs: Int, events: Int) {
            val jdbc = workflow.jdbc
            assertEquals(jobs, jdbc.count("jobs WHERE channel_id = ?", channel))
            assertEquals(events, jdbc.count("outbox_events WHERE channel_id = ?", channel))
            val requests = jdbc.count("idempotent_requests WHERE channel_id = ? AND operation = 'startDiscoveryRun'", channel)
            assertEquals(jobs, requests)
        }

        val response = start(original)
        val done = service.get(workflow.actor, UUID.fromString(response.body))
        val command = workflow.commands(done).single()
        val running = (acceptance.accept(command) as AcceptResult.Accepted).job
        assertTrue(completion.succeed(running))
        assertRows(1, 2) // 최초 명령과 성공 이벤트

        try {
            pauses.change(first, true)
            pauses.change(last, true)
            assertThrows(JobStateConflictException::class.java) { start(fresh) }
            assertRows(1, 2)

            pauses.change(first, false)
            assertThrows(JobStateConflictException::class.java) { start(fresh) }
            assertEquals(response, start(original))
            assertRows(1, 2)
        } finally {
            pauses.change(first, false)
            pauses.change(last, false)
        }

        assertEquals(response, start(original))
        assertRows(1, 2)
        val next = start(fresh)
        assertNotEquals(response.body, next.body)
        assertEquals(next, start(fresh))
        assertRows(2, 3)
        val created = service.get(workflow.actor, UUID.fromString(next.body))
        assertEquals(JobStatus.READY, created.status)
        assertEquals(1, workflow.commands(created).size)
        assertEquals(JobStatus.SUCCEEDED.name, workflow.status(done))
        assertEquals(listOf(command), workflow.commands(done))
        assertEquals(listOf("SUCCEEDED"), workflow.outcomes(done))
    }
}
