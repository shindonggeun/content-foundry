package foundry

import foundry.application.budget.BudgetLedger
import foundry.application.budget.ProviderCall
import foundry.application.budget.ProviderCalls
import foundry.domainlayer.job.application.port.out.JobStore
import foundry.domainlayer.job.application.port.out.OutboxStore
import foundry.domainlayer.job.application.service.JobAcceptance
import foundry.domainlayer.job.application.service.JobRecovery
import foundry.domainlayer.job.application.service.JobService
import foundry.domainlayer.job.application.service.Resolution
import foundry.domainlayer.job.domain.model.AcceptResult
import foundry.domainlayer.job.domain.model.Job
import foundry.domainlayer.job.domain.model.JobStatus
import foundry.domainlayer.provider.adapter.out.fake.FakeProvider
import foundry.domainlayer.provider.adapter.out.fake.FakeProvider.Scenario
import foundry.domainlayer.provider.domain.model.ImageInput
import foundry.global.hash.stableHash
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.StoredResponse
import foundry.support.BUDGET_NOW
import foundry.support.TestAccount
import foundry.support.Workflow
import foundry.support.WorkflowTest
import foundry.support.poolUsage
import foundry.support.randomKey
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Duration
import java.time.ZoneOffset

/** P1-20: 공급사 요청의 예약과 작업의 회수가 함께 맞는다. 요청만의 동작은 [ProviderCallsPostgresTest] 가 본다. */
@WorkflowTest
class ProviderCallRecoveryPostgresTest @Autowired constructor(
    private val workflow: Workflow,
    private val acceptance: JobAcceptance,
    private val service: JobService,
    private val ledger: BudgetLedger,
    private val jobs: JobStore,
    private val outbox: OutboxStore,
    private val transactions: TransactionTemplate,
) {
    @Test
    fun `an expired lease leaves the job waiting for reconciliation with its reservation held`() {
        workflow.reset()
        val account = TestAccount(workflow.jdbc)
        val pool = account.pool("5")
        val fake = FakeProvider(Scenario.LOSE_RESPONSE, account.model)
        val calls = ProviderCalls(ledger, fake, Clock.fixed(BUDGET_NOW, ZoneOffset.UTC))
        fun call(running: Job, generation: Int): ProviderCall {
            val accepted = acceptance.accept(workflow.command(running, generation)) as AcceptResult.Accepted
            return ProviderCall(accepted.job.id, accepted.job.generation, account.id, ImageInput("바다", 1080, 1920))
        }

        val job = workflow.startRun()
        // 응답을 잃고 작업의 실패를 적기 전에 죽었다
        val first = call(job, generation = 1).also { runCatching { calls.submit(it) } }
        workflow.expireLease(job)
        // 앱에는 외부 효과가 있는 종류가 아직 없다
        val recovery = JobRecovery(jobs, outbox, joinGrace = Duration.ZERO) { true }
        repeat(2) { transactions.executeWithoutResult { recovery.reclaimExpired(); recovery.releaseDueRetries() } }
        assertEquals("NEEDS_RECONCILIATION" to 1, workflow.status(job) to workflow.commands(job).size)
        assertEquals(listOf("UNKNOWN") to "1/0", account.states() to workflow.jdbc.poolUsage(pool))

        val request = IdempotentRequest("reconcileJob", randomKey(), stableHash("test"))
        service.reconcile(
            workflow.actor, job.id, Resolution.REDISPATCH, JobStatus.NEEDS_RECONCILIATION, 1, request, "trace",
        ) { StoredResponse(202, "{}") }
        val second = call(job, generation = 2)
        calls.collect(calls.submit(second))
        assertEquals(listOf("SETTLED") to "0/1", account.states() to workflow.jdbc.poolUsage(pool))
        assertEquals(listOf(1, 0), listOf(first, second).map { fake.submitCount(it.requestKey) })
    }
}
