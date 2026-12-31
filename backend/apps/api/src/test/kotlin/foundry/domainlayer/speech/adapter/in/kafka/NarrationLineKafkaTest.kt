package foundry.domainlayer.speech.adapter.`in`.kafka

import foundry.domainlayer.auth.adapter.out.security.BcryptPasswordHasher
import foundry.domainlayer.channel.application.port.out.ProductionSettingsStore
import foundry.domainlayer.content.domain.model.RevisionDraft
import foundry.domainlayer.content.domain.model.RevisionSummary
import foundry.domainlayer.content.domain.model.SceneDraft
import foundry.domainlayer.job.adapter.`in`.kafka.JobCommandContainers
import foundry.domainlayer.job.application.port.out.ProductionPauseStore
import foundry.domainlayer.job.application.service.JobService
import foundry.domainlayer.job.domain.model.Job
import foundry.domainlayer.job.domain.model.JobType
import foundry.domainlayer.job.domain.model.ProductionPause
import foundry.domainlayer.provider.adapter.out.fake.FakeProvider
import foundry.domainlayer.provider.application.port.out.ProviderPort
import foundry.domainlayer.provider.domain.model.Capability
import foundry.domainlayer.provider.domain.model.PreparedRequest
import foundry.domainlayer.provider.domain.model.ProviderRequestRef
import foundry.domainlayer.provider.domain.model.ProviderStatus
import foundry.domainlayer.provider.domain.model.SpeechInput
import foundry.domainlayer.provider.domain.model.Submission
import foundry.domainlayer.provider.domain.model.UsageUnit
import foundry.domainlayer.speech.application.service.NarrationPlanService
import foundry.domainlayer.speech.domain.model.NarrationTrack
import foundry.global.hash.stableHash
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.StoredResponse
import foundry.support.KafkaEnv
import foundry.support.ReviewedScript
import foundry.support.TestAccount
import foundry.support.TestMinio
import foundry.support.Workflow
import foundry.support.WorkflowTest
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.apiPort
import foundry.support.count
import foundry.support.eventually
import foundry.support.json
import foundry.support.poolUsage
import foundry.support.randomKey
import foundry.support.request
import foundry.support.startRole
import foundry.support.startWorkflowApi
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.annotation.Autowired
import tools.jackson.databind.JsonNode
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/** P3-28. worker 가 줄 음성 작업을 받아 끝낸다. 한 줄 안에서 멈춘 지점마다의 동작은 NarrationLineGeneratorTest 가 본다. */
@WorkflowTest
class NarrationLineKafkaTest @Autowired constructor(
    private val workflow: Workflow,
    private val beans: BeanFactory,
    private val settings: ProductionSettingsStore,
    private val plans: NarrationPlanService,
    private val jobs: JobService,
    private val pauses: ProductionPauseStore,
) {
    private val env = KafkaEnv("job.discovery.v1", "job.speech.v1", "workflow.events.v1")
    private lateinit var script: ReviewedScript
    private lateinit var revision: RevisionSummary
    private lateinit var approval: UUID
    private lateinit var track: NarrationTrack
    private lateinit var account: TestAccount
    private lateinit var pool: UUID

    @BeforeEach
    fun approveScript() {
        workflow.reset()
        val current = checkNotNull(settings.findCurrent(workflow.channel))
        settings.insert(workflow.channel, current.version + 1, current.values.copy(voiceId = "fake-ko"), workflow.actor.userId)
        script = ReviewedScript(beans, workflow.actor, workflow.channel)
        revision = script.edit(
            RevisionDraft("제목", listOf(SceneDraft(5000, narration = "첫 줄입니다\n둘째 줄", caption = "첫 줄입니다\n둘째 줄"))),
        )
        approval = script.decide(revision)
        track = plans.plan(workflow.channel, revision.id)
        account = TestAccount(workflow.jdbc, model = "fake")
        account.price(UsageUnit.CHARACTERS, capability = Capability.SPEECH)
        // worker 는 실제 시계를 쓴다
        pool = account.pool("1000", unit = UsageUnit.CHARACTERS, at = Instant.now())
    }

    @Test
    fun `a line job waits for a worker with a storage and is bought and saved once`() {
        val provider = Holding()
        val job = start(lineNo = 2)
        startRole(env, "orchestrator", *FAST).use {
            startRole(env, "worker", provider = provider).use { worker ->
                eventually { workflow.outboxStatus(workflow.eventId(job)) == "SENT" }
                val topics = worker.getBean(JobCommandContainers::class.java).containers.map { it.containerProperties.topics?.toList() }
                assertEquals(listOf(listOf(env.settings.topic("job.discovery.v1"))), topics)
            }
            assertEquals("READY" to 0, workflow.status(job) to workflow.attempts(job))

            startRole(env, "worker", *STORAGE, provider = provider).use { eventually { workflow.status(job) == "SUCCEEDED" } }
        }
        val text = track.lines[1].spokenText
        assertEquals(listOf(text), provider.sent)
        assertEquals(listOf("SETTLED") to "0/${text.length}", account.states() to workflow.jdbc.poolUsage(pool))
        assertEquals(listOf(text), savedTexts())
        assertEquals(1, workflow.jdbc.count("assets WHERE channel_id = ?", workflow.channel))
        assertEquals(1, TestMinio.objects("channels/${workflow.channel}/").size)
        assertEquals(listOf("SUCCEEDED"), workflow.outcomes(job))
        assertEquals(listOf("JOB_SUCCEEDED", "NARRATION_LINE_REQUESTED"), workflow.outbox(job))
    }

    /** P3-27. 접수가 적은 입력을 worker 가 그대로 실행한다. 다 만들면 같은 요청이 새 작업 없이 끝난다. */
    @Test
    fun `accepted jobs make every line of the script`() {
        account.leaveAlone()
        val accepted = ask()
        assertEquals("${track.id}", accepted["trackId"].asString())
        val ids = accepted["jobs"].values().map { UUID.fromString(it["jobId"].asString()) }
        assertEquals(2, ids.size)

        val provider = Holding()
        startRole(env, "orchestrator", *FAST).use {
            startRole(env, "worker", *STORAGE, provider = provider).use {
                eventually { workflow.jdbc.count("jobs WHERE channel_id = ? AND status = 'SUCCEEDED'", workflow.channel) == 2 }
            }
        }
        val texts = track.lines.map { it.spokenText }
        assertEquals(texts.sorted() to texts.sorted(), provider.sent.sorted() to savedTexts().sorted())
        assertEquals("0/${texts.sumOf { it.length }}", workflow.jdbc.poolUsage(pool))

        val again = ask()
        assertEquals(listOf(2, 2, 0), listOf(again["lineCount"].asInt(), again["readyCount"].asInt(), again["jobs"].size()))
        assertEquals(2, workflow.jdbc.count("jobs WHERE channel_id = ?", workflow.channel))
    }

    /** 접수가 만든 작업도 정지하면 보류한다. 그동안 다시 접수해도 새 작업을 만들거나 거절하지 않는다. */
    @Test
    fun `accepted jobs held by a pause are not made again and run once after resume`() {
        account.leaveAlone()
        val ids = ask()["jobs"].values().map { it["jobId"] }
        val provider = Holding()
        val channel = ProductionPause.Channel(workflow.channel)
        fun count(where: String) = workflow.jdbc.count("jobs WHERE channel_id = ? AND $where", workflow.channel)
        startRole(env, "orchestrator", *FAST).use {
            pauses.change(channel, true)
            startRole(env, "worker", *STORAGE, provider = provider).use {
                eventually { count("status = 'RETRY_WAIT' AND last_error_code = 'PRODUCTION_HELD' AND attempt = 0") == 2 }
                val again = ask()["jobs"].values()
                assertEquals(ids, again.map { it["jobId"] })
                assertEquals(setOf("RETRY_WAIT" to false), again.map { it["status"].asString() to it["created"].asBoolean() }.toSet())
                assertEquals(2 to emptyList<String>(), count("true") to provider.sent)

                pauses.change(channel, false)
                // 재개 직전에 보류한 작업은 최대 60초를 기다린다
                workflow.jdbc.sql("UPDATE jobs SET next_run_at = clock_timestamp() WHERE channel_id = ? AND status = 'RETRY_WAIT'")
                    .param(workflow.channel).update()
                eventually { count("status = 'SUCCEEDED' AND attempt = 1") == 2 }
            }
        }
        assertEquals(track.lines.map { it.spokenText }.sorted(), provider.sent.sorted())
        assertEquals(2, count("true"))
    }

    /** 산 음성이 올 수 있어 사람이 대조할 때까지 멈춘다. 그 실행은 자리를 돌려주어 다른 줄은 계속 만든다. */
    @ParameterizedTest
    @ValueSource(strings = ["LEASE_EXPIRED", "CANCEL_REQUESTED"])
    fun `a job stopped with an open request waits for a person and is not bought again`(reason: String) {
        val (held, next) = track.lines.map { it.spokenText }
        val provider = Holding(held)
        val job = start(lineNo = 1)
        startRole(env, "orchestrator", *FAST).use {
            startRole(env, "worker", *STORAGE, "--foundry.worker.heartbeat-interval=200ms", provider = provider).use {
                eventually { provider.waiting }
                if (reason == "LEASE_EXPIRED") assertEquals(1, workflow.expireLease(job)) else cancel(job)
                eventually { workflow.status(job) == "NEEDS_RECONCILIATION" }
                assertEquals(reason, workflow.jobRow(job)["last_error_code"].asString())

                // 자리가 하나라 앞의 실행이 멈춰야 시작한다. 끝날 때까지 복구가 여러 번 돈다
                val other = start(lineNo = 2)
                eventually { workflow.status(other) == "SUCCEEDED" }
            }
        }
        assertEquals("NEEDS_RECONCILIATION", workflow.status(job))
        assertEquals(1 to 1, workflow.commands(job).size to workflow.attempts(job))
        assertEquals(listOf(held, next), provider.sent)
        assertEquals(listOf("SUBMITTED", "SETTLED"), account.states())
        assertEquals("${held.length}/${next.length}", workflow.jdbc.poolUsage(pool))
        assertEquals(listOf(next), savedTexts())
    }

    private fun ask(): JsonNode {
        val user = workflow.jdbc.addUser(BcryptPasswordHasher())
        workflow.jdbc.addMember(workflow.channel, user, "EDITOR")
        return startWorkflowApi("NARRATION_JOBS_ENABLED=true") { api ->
            request(
                api.apiPort, "POST", "/api/v1/revisions/${revision.id}/narration-jobs", *user.openSession(api.apiPort).headers,
                "If-Match", "\"${script.version}\"", "Idempotency-Key", randomKey(),
            ).json("NarrationJobsAccepted", 202)
        }
    }

    private fun start(lineNo: Int): Job {
        val input = mapOf("trackId" to "${track.id}", "lineNo" to "$lineNo", "accountId" to "${account.id}", "round" to "1")
        return script.start(revision, approval, input, JobType.NARRATION_LINE)
    }

    private fun cancel(job: Job) {
        val request = IdempotentRequest("cancelJob", randomKey(), stableHash("test"))
        jobs.cancel(workflow.actor, job.id, request, "trace") { StoredResponse(200, "{}") }
    }

    private fun savedTexts(): List<String> =
        workflow.jdbc.sql("SELECT spoken_text FROM narration_lines WHERE channel_id = ?").param(workflow.channel)
            .query { rs, _ -> rs.getString(1) }.list()

    /** 받은 문구를 남기는 가짜 공급사. [held] 를 읽는 요청은 접수만 하고 끝내지 않는다. */
    private class Holding(private val held: String? = null, private val real: ProviderPort = FakeProvider()) : ProviderPort by real {
        val sent = CopyOnWriteArrayList<String>()

        /** 접수한 [held] 의 결과를 묻기 시작했다. */
        @Volatile
        var waiting = false
            private set

        @Volatile
        private var open: ProviderRequestRef? = null

        override fun submit(prepared: PreparedRequest): Submission {
            val text = (prepared.request.input as SpeechInput).spokenText
            sent += text
            return real.submit(prepared).also { if (text == held) open = it.ref }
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
