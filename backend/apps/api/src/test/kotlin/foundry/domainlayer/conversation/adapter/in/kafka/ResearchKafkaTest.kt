package foundry.domainlayer.conversation.adapter.`in`.kafka

import foundry.domainlayer.discovery.application.port.out.ResearchRunStore
import foundry.domainlayer.discovery.domain.model.ResearchStarter
import foundry.domainlayer.job.application.port.out.JobStore
import foundry.domainlayer.job.application.port.out.OutboxStore
import foundry.domainlayer.job.application.port.out.ProductionPauseStore
import foundry.domainlayer.job.application.service.JobService
import foundry.domainlayer.job.application.service.Resolution
import foundry.domainlayer.job.domain.model.EventEnvelope
import foundry.domainlayer.job.domain.model.Job
import foundry.domainlayer.job.domain.model.JobStatus
import foundry.domainlayer.job.domain.model.JobTopic
import foundry.domainlayer.job.domain.model.JobType
import foundry.domainlayer.job.domain.model.NewJob
import foundry.domainlayer.job.domain.model.ProductionPause
import foundry.domainlayer.topic.application.port.out.TopicStore
import foundry.domainlayer.topic.domain.model.NewTopic
import foundry.domainlayer.topic.domain.model.TopicStatus
import foundry.global.hash.stableHash
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.StoredResponse
import foundry.support.KafkaEnv
import foundry.support.ResearchingText
import foundry.support.ResearchingText.Companion.done
import foundry.support.Workflow
import foundry.support.WorkflowTest
import foundry.support.count
import foundry.support.eventually
import foundry.support.randomKey
import foundry.support.researchAnswer
import foundry.support.sampleDraft
import foundry.support.startRole
import foundry.support.toBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/** P2-64. 조사를 실행하라고 정한 worker 가 조사 작업을 받는다. 멈춘 지점마다의 동작은 ResearchHandlerTest 가 본다. */
@WorkflowTest
@Timeout(180)
class ResearchKafkaTest @Autowired constructor(
    private val workflow: Workflow,
    private val transactions: TransactionTemplate,
    private val topics: TopicStore,
    private val jobs: JobStore,
    private val outbox: OutboxStore,
    private val runs: ResearchRunStore,
    private val service: JobService,
    private val pauses: ProductionPauseStore,
) {
    private val env = KafkaEnv("job.discovery.v1", "job.research.v1", "workflow.events.v1")
    private val text = ResearchingText()

    @BeforeEach
    fun reset() {
        workflow.reset()
        workflow.jdbc.sql("DELETE FROM text_provider_pauses").update()
    }

    @Test
    fun `a research job waits for a worker told to run it`() {
        // 한 번 다시 써야 확인된다. 다시 쓰기는 도구 없이 묻는다
        text.answer = { done(researchAnswer(relation = "CONTEXT")) }
        val job = start()
        startRole(env, "orchestrator", *FAST).use {
            startRole(env, "worker", text = text).use { eventually { workflow.outboxStatus(workflow.eventId(job)) == "SENT" } }
            assertEquals("READY" to 0, workflow.status(job) to workflow.attempts(job))
            startRole(env, "worker", *RESEARCH, text = text).use {
                startRole(env, "worker", *RESEARCH, text = text).use { eventually { workflow.status(job) == "SUCCEEDED" } }
            }
        }
        // 회차를 저장하고 초안까지 받았다
        val run = row(job)
        assertEquals(listOf("DONE", "COMPLETED", 1), listOf("stage", "outcome", "research_revision").map(run::get))
        assertEquals(listOf("COMPLETED", "COMPLETED", "COMPLETED"), answers(job))
        val drafted = workflow.jdbc.sql("SELECT body FROM conversation_messages WHERE id = ?").param(run["draft_message_id"])
        assertEquals(sampleDraft.toBody(), drafted.query(String::class.java).single())
        assertEquals(listOf(3, 1, 1, 1), listOf(text.questions, text.rewrites.size, text.drafts.size, workflow.attempts(job)))
    }

    /** P3-52. 정지한 채널의 명령은 묻지 않고 보류하고, 재개하면 한 번만 실행한다. 첫 실행이어도 generation 은 1이 아니다. */
    @Test
    fun `a job held by a pause asks once after resume`() {
        val channel = ProductionPause.Channel(workflow.channel)
        val job = start()
        val before = row(job)
        var open: Any? = null
        text.answer = {
            open = row(job)["open_generation"]
            done(researchAnswer())
        }
        startRole(env, "orchestrator", *FAST).use {
            pauses.change(channel, true)
            startRole(env, "worker", *RESEARCH, text = text).use {
                eventually { workflow.status(job) == "RETRY_WAIT" }
                val held = workflow.jobRow(job)
                assertEquals("PRODUCTION_HELD" to 0, held["last_error_code"].asString() to held["attempt"].asInt())
                assertEquals(0 to before, text.requests.size to row(job))

                pauses.change(channel, false)
                // 재개 직전에 보류한 작업은 최대 60초를 기다린다
                workflow.makeDue(job)
                eventually { workflow.status(job) == "SUCCEEDED" }
            }
        }
        val ended = workflow.jobRow(job)
        assertEquals(listOf(1, 2), listOf("attempt", "dispatch_generation").map { ended[it].asInt() })
        assertEquals("COMPLETED" to 1, row(job).let { it["outcome"] to it["research_revision"] })
        assertEquals(Triple(2, 1, 2), Triple(text.questions, text.drafts.size, open))
        assertEquals(2, workflow.commands(job).size)
    }

    /** 배포의 종료 유예 90초 안에 답변을 닫고 끝난다. 답을 모르므로 다음 worker 가 다시 묻지 않는다. */
    @Test
    fun `a worker that shuts down closes the answer it was receiving`() {
        text.answer = { emptyList() }
        val job = start()
        startRole(env, "orchestrator", *FAST).use {
            val worker = startRole(env, "worker", *RESEARCH, text = text)
            val answer = text.awaitCall()
            val took = measureTime { worker.close() }
            assertTrue(took < 20.seconds, "$took")
            assertTrue(answer.isClosed)
            assertEquals("NEEDS_RECONCILIATION", workflow.status(job))
            assertEquals(listOf("INTERRUPTED/SERVER_STOPPED"), answers(job))

            startRole(env, "worker", *RESEARCH, text = text).use {
                val other = start()
                text.awaitCall().emit(*done("주장을 찾지 못했습니다.").toTypedArray())
                eventually { workflow.status(other) == "SUCCEEDED" }
            }
        }
        assertEquals("NEEDS_RECONCILIATION" to 1, workflow.status(job) to workflow.attempts(job))
        assertEquals(2, text.questions)
    }

    /** 앞의 실행은 lease 를 잃은 것을 heartbeat 로 알고 멈춘다. 그 답변은 되살린 실행이 닫거나 스스로 닫는다. */
    @Test
    fun `a job reopened while its answer is streaming asks once more`() {
        text.answer = { emptyList() }
        val job = start()
        startRole(env, "orchestrator", *FAST).use {
            startRole(env, "worker", *RESEARCH, "--foundry.worker.heartbeat-interval=200ms", text = text).use {
                val lost = text.awaitCall()
                assertEquals(1, workflow.expireLease(job))
                eventually { workflow.status(job) == "NEEDS_RECONCILIATION" }
                assertTrue(lost.awaitClosed())
                text.answer = { done(researchAnswer()) }
                redispatch(job)
                eventually { workflow.status(job) == "SUCCEEDED" }
            }
        }
        assertEquals("DONE" to 1, row(job).let { it["stage"] to it["research_revision"] })
        assertEquals(Triple(3, 1, 2), Triple(text.questions, text.drafts.size, workflow.attempts(job)))
        assertEquals(listOf("INTERRUPTED", "COMPLETED", "COMPLETED"), answers(job).map { it.substringBefore('/') })
        assertEquals(1, workflow.jdbc.count("claim_pack_seals WHERE channel_id = ?", workflow.channel))
    }

    private fun start(): Job = checkNotNull(
        transactions.execute {
            val topic = topics.insert(UUID.randomUUID(), workflow.channel, NewTopic("해저 케이블은 누가 잇나", null), TopicStatus.TRIAGED)
            val id = UUID.randomUUID()
            val new = NewJob(id, workflow.channel, JobType.TOPIC_RESEARCH, mapOf("requestId" to "$id"), "trace-$id", topic = JobTopic(topic.id, 0))
            jobs.insertReady(new).also {
                outbox.append(it.type.topicSuffix, "$id", EventEnvelope.requested(it, it.createdAt))
                runs.insert(it, ResearchStarter.USER, workflow.actor.userId)
            }
        },
    )

    private fun redispatch(job: Job) {
        val request = IdempotentRequest("reconcileJob", randomKey(), stableHash("test"))
        service.reconcile(workflow.actor, job.id, Resolution.REDISPATCH, JobStatus.NEEDS_RECONCILIATION, 1, request, "trace") {
            StoredResponse(200, "{}")
        }
    }

    private fun row(job: Job) = workflow.jdbc.sql("SELECT * FROM research_runs WHERE id = ?").param(job.id).query().singleRow()

    private fun answers(job: Job): List<String> = workflow.jdbc.sql(
        """
        SELECT concat_ws('/', m.state, m.reason) FROM conversation_messages m JOIN research_runs r USING (conversation_id)
        WHERE r.id = ? AND m.state IS NOT NULL ORDER BY m.seq
        """,
    ).param(job.id).query(String::class.java).list().filterNotNull()

    private companion object {
        val FAST = arrayOf("--foundry.relay.poll-interval=100ms", "--foundry.recovery.poll-interval=100ms")
        val RESEARCH = arrayOf("--RESEARCH_RUN_ON=worker")
    }
}
