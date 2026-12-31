package foundry.domainlayer.production.adapter.`in`.kafka

import foundry.domainlayer.job.adapter.`in`.kafka.JobCommandContainers
import foundry.domainlayer.job.application.service.JobService
import foundry.domainlayer.job.domain.model.Job
import foundry.domainlayer.job.domain.model.JobType
import foundry.domainlayer.production.domain.model.Production
import foundry.domainlayer.production.domain.model.SceneAssetJob
import foundry.domainlayer.production.domain.model.SceneStep
import foundry.domainlayer.provider.adapter.out.fake.FakeProvider
import foundry.domainlayer.provider.adapter.out.fake.FakeProvider.Scenario
import foundry.domainlayer.provider.application.port.out.ProviderPort
import foundry.domainlayer.provider.domain.model.Capability
import foundry.domainlayer.provider.domain.model.ImageInput
import foundry.domainlayer.provider.domain.model.PreparedRequest
import foundry.domainlayer.provider.domain.model.ProviderInput
import foundry.domainlayer.provider.domain.model.ProviderRequestRef
import foundry.domainlayer.provider.domain.model.ProviderStatus
import foundry.domainlayer.provider.domain.model.Submission
import foundry.domainlayer.provider.domain.model.UsageUnit
import foundry.domainlayer.provider.domain.model.VideoInput
import foundry.global.hash.stableHash
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.StoredResponse
import foundry.support.KafkaEnv
import foundry.support.ReviewedProduction
import foundry.support.TestAccount
import foundry.support.TestMinio
import foundry.support.Workflow
import foundry.support.WorkflowTest
import foundry.support.count
import foundry.support.eventually
import foundry.support.poolUsage
import foundry.support.randomKey
import foundry.support.scenePromptDraft
import foundry.support.startRole
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.annotation.Autowired
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/** P3-48. worker 가 장면 작업을 받아 끝낸다. 한 작업 안에서 멈춘 지점마다의 동작은 SceneAssetHandlerTest 가 본다. */
@WorkflowTest
class SceneAssetKafkaTest @Autowired constructor(
    private val workflow: Workflow,
    private val beans: BeanFactory,
    private val jobs: JobService,
) {
    private val env = KafkaEnv("job.discovery.v1", "job.asset.v1", "workflow.events.v1")
    private lateinit var reviewed: ReviewedProduction
    private lateinit var production: Production
    private lateinit var account: TestAccount
    private lateinit var images: UUID

    @BeforeEach
    fun startProduction() {
        workflow.reset()
        reviewed = ReviewedProduction(beans, workflow.actor, workflow.channel, scenePromptDraft())
        production = reviewed.start()
        account = TestAccount(workflow.jdbc, model = "fake")
        account.price(UsageUnit.SECONDS, capability = Capability.VIDEO)
        // worker 는 실제 시계를 쓴다
        images = account.pool("100", unit = UsageUnit.IMAGES, at = Instant.now())
        account.pool("100", unit = UsageUnit.SECONDS, at = Instant.now())
    }

    @Test
    fun `scene jobs wait for a worker with a storage and are made once by two workers`() {
        val provider = Recording()
        val image = start(SceneStep.IMAGE)
        startRole(env, "orchestrator", *FAST).use {
            startRole(env, "worker", provider = provider).use { worker ->
                eventually { workflow.outboxStatus(workflow.eventId(image)) == "SENT" }
                val topics = worker.getBean(JobCommandContainers::class.java).containers.map { it.containerProperties.topics?.toList() }
                assertEquals(listOf(listOf(env.settings.topic("job.discovery.v1"))), topics)
            }
            assertEquals("READY" to 0, workflow.status(image) to workflow.attempts(image))

            startRole(env, "worker", *STORAGE, provider = provider).use {
                startRole(env, "worker", *STORAGE, provider = provider).use {
                    eventually { workflow.status(image) == "SUCCEEDED" }
                    val video = start(SceneStep.VIDEO)
                    eventually { workflow.status(video) == "SUCCEEDED" }
                }
            }
        }
        assertEquals(listOf(ImageInput::class, VideoInput::class), provider.sent.map { it::class })
        assertEquals(listOf("SETTLED", "SETTLED"), account.states())
        assertEquals(2, workflow.jdbc.count("scene_assets WHERE production_id = ?", production.id))
        assertEquals(2, TestMinio.objects("channels/${workflow.channel}/").size)
        assertEquals(listOf("SUCCEEDED"), workflow.outcomes(image))
        assertEquals(listOf("JOB_SUCCEEDED", "SCENE_ASSET_REQUESTED"), workflow.outbox(image))
    }

    /** 산 결과가 올 수 있어 사람이 대조할 때까지 멈춘다. 그 실행은 자리를 돌려주어 다른 장면은 계속 만든다. */
    @ParameterizedTest
    @ValueSource(strings = ["LEASE_EXPIRED", "CANCEL_REQUESTED"])
    fun `a scene stopped with an open request waits for a person and is not bought again`(reason: String) {
        val provider = Recording(held = "picture 1")
        val job = start(SceneStep.IMAGE)
        startRole(env, "orchestrator", *FAST).use {
            startRole(env, "worker", *STORAGE, "--foundry.worker.heartbeat-interval=200ms", provider = provider).use {
                eventually { provider.waiting }
                if (reason == "LEASE_EXPIRED") assertEquals(1, workflow.expireLease(job)) else cancel(job)
                eventually { workflow.status(job) == "NEEDS_RECONCILIATION" }
                assertEquals(reason, workflow.jobRow(job)["last_error_code"].asString())

                // 자리가 하나라 앞의 실행이 멈춰야 시작한다. 끝날 때까지 복구가 여러 번 돈다
                val other = start(SceneStep.IMAGE, scene = 1)
                eventually { workflow.status(other) == "SUCCEEDED" }
            }
        }
        assertEquals("NEEDS_RECONCILIATION", workflow.status(job))
        assertEquals(1 to 1, workflow.commands(job).size to workflow.attempts(job))
        assertEquals(listOf("picture 1", "picture 2"), provider.sent.map { (it as ImageInput).prompt })
        assertEquals(listOf("SUBMITTED", "SETTLED") to "1/1", account.states() to workflow.jdbc.poolUsage(images))
        assertEquals(1, workflow.jdbc.count("scene_assets WHERE production_id = ?", production.id))
        assertEquals(0, workflow.jdbc.count("scene_regenerations WHERE production_id = ?", production.id))
    }

    /** 사람 없이 복구가 다시 낸다. 두 번째 실패에서는 내지 않는다. */
    @Test
    fun `a failed scene is made again once without a person`() {
        val provider = Recording(Scenario.FAIL)
        val job = start(SceneStep.IMAGE)
        startRole(env, "orchestrator", *FAST).use {
            startRole(env, "worker", *STORAGE, provider = provider).use {
                eventually { workflow.status(job) == "RETRY_WAIT" }
                assertEquals(1, workflow.jdbc.count("scene_regenerations WHERE job_id = ?", job.id))
                assertEquals(1, workflow.makeDue(job))
                eventually { workflow.status(job) == "FAILED" }
            }
        }
        assertEquals("SCENE_GENERATION_FAILED", workflow.jobRow(job)["last_error_code"].asString())
        assertEquals(2 to 2, provider.sent.size to workflow.commands(job).size)
        assertEquals(listOf("SETTLED", "SETTLED") to "0/0", account.states() to workflow.jdbc.poolUsage(images))
        assertEquals(1, workflow.jdbc.count("scene_regenerations WHERE production_id = ?", production.id))
    }

    private fun start(step: SceneStep, scene: Int = 0): Job {
        val target = SceneAssetJob(production.id, reviewed.scenes[scene], step, round = 1, account.id, sceneMs = 5_000)
        return reviewed.run { script.start(revision, scriptApproval, target.toInput(), JobType.SCENE_ASSET, target.id) }
    }

    private fun cancel(job: Job) {
        val request = IdempotentRequest("cancelJob", randomKey(), stableHash("test"))
        jobs.cancel(workflow.actor, job.id, request, "trace") { StoredResponse(200, "{}") }
    }

    /** 받은 요청을 남기는 가짜 공급사. 문구가 [held] 인 그림은 접수만 하고 끝내지 않는다. */
    private class Recording(
        scenario: Scenario = Scenario.SUCCEED, private val held: String? = null,
        private val real: ProviderPort = FakeProvider(scenario),
    ) : ProviderPort by real {
        val sent = CopyOnWriteArrayList<ProviderInput>()

        /** 접수한 [held] 의 결과를 묻기 시작했다. */
        @Volatile
        var waiting = false
            private set

        @Volatile
        private var open: ProviderRequestRef? = null

        override fun submit(prepared: PreparedRequest): Submission {
            val input = prepared.request.input
            sent += input
            return real.submit(prepared).also { if (input is ImageInput && input.prompt == held) open = it.ref }
        }

        override fun poll(ref: ProviderRequestRef): ProviderStatus {
            if (ref != open) return real.poll(ref)
            waiting = true
            return ProviderStatus.ACCEPTED
        }
    }

    private companion object {
        val FAST = arrayOf("--foundry.relay.poll-interval=100ms", "--foundry.recovery.poll-interval=100ms")
        val STORAGE by lazy { TestMinio.settings.map { "--$it" }.toTypedArray() }
    }
}
