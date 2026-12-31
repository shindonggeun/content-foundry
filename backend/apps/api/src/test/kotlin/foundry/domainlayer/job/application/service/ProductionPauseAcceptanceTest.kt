package foundry.domainlayer.job.application.service

import foundry.domainlayer.job.domain.model.IgnoreReason
import foundry.domainlayer.job.domain.model.JobCommand
import foundry.domainlayer.job.domain.model.JobStatus
import foundry.domainlayer.job.domain.model.JobType
import foundry.domainlayer.job.domain.model.LockedJob
import foundry.domainlayer.job.domain.model.ProductionPause
import foundry.domainlayer.job.domain.model.ProductionPausePolicy
import foundry.domainlayer.job.domain.model.ProductionStep
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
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
