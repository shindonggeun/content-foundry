package foundry

import foundry.domainlayer.auth.adapter.out.security.BcryptPasswordHasher
import foundry.domainlayer.job.domain.model.DeadLetterReason
import foundry.domainlayer.job.domain.model.IgnoreReason
import foundry.domainlayer.job.domain.model.JobType
import foundry.domainlayer.provider.domain.model.UsageUnit
import foundry.global.metrics.CallOperation
import foundry.global.metrics.CallOutcome
import foundry.global.metrics.CallTarget
import foundry.support.KafkaEnv
import foundry.support.RecordingHandler
import foundry.support.Series
import foundry.support.Workflow
import foundry.support.WorkflowTest
import foundry.support.addUser
import foundry.support.apiPort
import foundry.support.assertError
import foundry.support.eventually
import foundry.support.newChannel
import foundry.support.newContent
import foundry.support.newTopic
import foundry.support.parseScrape
import foundry.support.request
import foundry.support.scrape
import foundry.support.startRole
import foundry.support.startRun
import foundry.support.startWorkflowApi
import foundry.support.value
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.ConfigurableApplicationContext
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** P5-02. 라벨에는 코드에 있는 값만 있다. ID 나 사용자 값이 들어가면 series 가 끝없이 늘고 밖으로 새어 나간다. */
@WorkflowTest
class MetricLabelsTest @Autowired constructor(private val workflow: Workflow) {
    private val env = KafkaEnv(COMMANDS, "$COMMANDS.dlt", EVENTS, "$EVENTS.dlt")
    private val admin = workflow.jdbc.addUser(BcryptPasswordHasher(), admin = true)

    @BeforeEach
    fun reset() = workflow.reset()

    @Test
    fun `labels hold only values that exist in the code`() {
        val planted = "label-canary-${UUID.randomUUID()}"
        val extended = CountDownLatch(1)
        val handler = RecordingHandler { job, _ ->
            when (job.attempt) {
                1 -> extended.await(60, TimeUnit.SECONDS)
                // lease 를 잃으면 interrupt 된다
                2 -> Thread.sleep(60_000)
            }
            error(planted)
        }
        startWorkflowApi { api ->
            startRole(env, "orchestrator", "--foundry.relay.poll-interval=100ms", "--METRICS_PORT=0", "--foundry.metrics.state-interval=1s", "--foundry.recovery.poll-interval=100ms")
                .use { orchestrator ->
                    startRole(env, "worker", "--METRICS_PORT=0", "--foundry.worker.heartbeat-interval=200ms", handler = handler).use { worker ->
                        val channel = useApi(api, planted)
                        insertJobOfUnknownType(channel)
                        eventually {
                            worker.series().value("foundry_job_heartbeats_total", "job_type" to "discovery_run", "result" to "extended") >= 1.0
                        }
                        // 같은 표본에서 읽어야 한다. 앞의 표본에는 아직 실행 중인 작업이 없을 수 있다
                        eventually { orchestrator.series().run { jobs("other", "ready") == 1.0 && jobs("discovery_run", "running") == 1.0 } }
                        extended.countDown()
                        countRecovery(channel, handler, orchestrator, worker)
                        countDeadLetters(orchestrator, worker)

                        val (web, state, work) = listOf(api, orchestrator, worker).map { it.series() }
                        assertTrue(state.value("foundry_provider_requests_unresolved", "provider" to "fake").isFinite())
                        assertTrue(state.value("foundry_outbox_published_total", "result" to "acked") >= 3.0)
                        assertEquals(3.0, work.value("foundry_job_queue_wait_seconds_count", "job_type" to "discovery_run"))
                        val uris = web.filter { it.name == "http_server_requests_seconds_count" }.map { it.labels.getValue("uri") }.toSet()
                        assertTrue(uris.containsAll(TEMPLATES), "$uris")

                        val all = web + state + work
                        all.filter { it.name.startsWith("foundry_") }.forEach(::assertAllowed)
                        val secrets = listOf(planted, admin.loginId, "$channel")
                        all.flatMap { it.labels.values }.toSet().forEach { value ->
                            assertTrue(!UUID_SHAPE.containsMatchIn(value) && secrets.none { it in value }, value)
                        }
                    }
                }
        }
    }

    /** 재시도, 회수, 실패를 한 번씩 거친다. 실제로 커밋된 자리에서 한 번만 세는지 본다. */
    private fun countRecovery(
        channel: UUID,
        handler: RecordingHandler,
        orchestrator: ConfigurableApplicationContext,
        worker: ConfigurableApplicationContext,
    ) {
        fun completions(result: String) =
            worker.series().value("foundry_job_completions_total", "job_type" to "discovery_run", "result" to result)
        eventually { completions("retry_wait") == 1.0 }
        change(channel, "RETRY_WAIT", "next_run_at = clock_timestamp()")
        // 첫 heartbeat 전에 만료시키면 시작하지 않는다
        eventually { handler.received.size == 2 }
        change(channel, "RUNNING", "lease_until = clock_timestamp() - INTERVAL '1 second'")
        eventually { completions("failed") == 1.0 }

        assertEquals(listOf(2.0, 1.0), listOf("threw", "lease_lost").map { worker.runs(it) })
        assertEquals(listOf(1.0, 0.0, 0.0), listOf("retry_wait", "lease_lost", "error").map { completions(it) })
        val counted = orchestrator.series()
        assertEquals(1.0, counted.value("foundry_job_retries_total", "job_type" to "discovery_run"), "회수는 재시도로 세지 않는다")
        assertEquals(1.0, counted.value("foundry_job_lease_reclaimed_total", "job_type" to "discovery_run", "result" to "ready"))
    }

    /** 두 구독이 결함 레코드를 옮긴 것을 센다. */
    private fun countDeadLetters(orchestrator: ConfigurableApplicationContext, worker: ConfigurableApplicationContext) {
        listOf(COMMANDS, EVENTS).forEach { env.send(it, 0, listOf("{}")) }
        listOf(worker to "discovery-v1", orchestrator to "orchestrator-v1").forEach { (app, role) ->
            eventually {
                app.series().value(
                    "foundry_dead_letters_total", "consumer_role" to role, "reason" to "unsupported_version", "result" to "published",
                ) == 1.0
            }
        }
        listOf(COMMANDS, EVENTS).forEach { assertEquals(1, env.records("$it.dlt").size) }
    }

    private fun change(channel: UUID, status: String, set: String) = assertEquals(
        1, workflow.jdbc.sql("UPDATE jobs SET $set WHERE channel_id = ? AND status = ?").params(channel, status).update(),
    )

    /** ID 와 사용자 값이 든 요청을 성공과 실패로 보낸다. */
    private fun useApi(api: ConfigurableApplicationContext, planted: String): UUID {
        val port = api.apiPort
        val session = admin.openSession(port)
        admin.login(port, password = planted)
        val channel = newChannel(port, session)
        val content = newContent(port, session, newTopic(port, session, channel))
        val job = session.startRun(port, channel)
        listOf("jobs/$job", "contents/$content", "contents/$content/history").forEach {
            assertEquals(200, request(port, "GET", "/api/v1/$it", *session.headers).statusCode())
        }
        listOf("/api/v1/jobs/${UUID.randomUUID()}", "/$planted", "/api/v1/$planted/$channel").forEach {
            assertError(404, "RESOURCE_NOT_FOUND", request(port, "GET", it, *session.headers))
        }
        return channel
    }

    /** 뒤의 버전이 만든 작업. */
    private fun insertJobOfUnknownType(channel: UUID) {
        workflow.jdbc.sql(
            """
            INSERT INTO jobs (id, channel_id, subject_type, subject_id, subject_version, type, parameter_hash, status, trace_id)
            VALUES (gen_random_uuid(), :channel, 'CHANNEL', :channel, 0, 'FUTURE_RUN', repeat('a', 64), 'READY', 'trace')
            """,
        ).param("channel", channel).update()
    }

    private fun assertAllowed(series: Series) = (series.labels - "le").forEach { (key, value) ->
        assertTrue(value in ALLOWED[key].orEmpty(), "${series.name} $key=$value")
    }

    private fun ConfigurableApplicationContext.series() = parseScrape(scrape())

    private fun List<Series>.jobs(type: String, status: String) = value("foundry_jobs", "job_type" to type, "status" to status)

    private fun ConfigurableApplicationContext.runs(outcome: String) =
        series().value("foundry_job_run_seconds_count", "job_type" to "discovery_run", "outcome" to outcome)

    private companion object {
        const val COMMANDS = "job.discovery.v1"
        const val EVENTS = "workflow.events.v1"
        val UUID_SHAPE = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-")
        val TEMPLATES = listOf("/api/v1/jobs/{jobId}", "/api/v1/contents/{contentId}", "/api/v1/contents/{contentId}/history")

        /** `docs/observability.md` 의 라벨 규칙. 키나 값을 더하면 함께 고친다. */
        val ALLOWED = mapOf(
            "provider" to setOf("fake", "openai", "google", "elevenlabs", "youtube", "other"),
            "pool" to setOf("per_day", "per_month", "per_none", "other"),
            "unit" to labels(UsageUnit.entries),
            "job_type" to labels(JobType.entries) + "other",
            "status" to setOf(
                "waiting_dependency", "ready", "running", "retry_wait", "awaiting_input", "blocked", "needs_reconciliation",
            ),
            "result" to setOf(
                "processed", "skipped", "accepted", "duplicate", "ignored", "error", "extended", "rejected",
                "held", "succeeded", "lease_lost", "acked", "failed",
                "retry_wait", "needs_reconciliation", "ready", "published", "unconfirmed",
            ),
            "reason" to labels(IgnoreReason.entries) + labels(DeadLetterReason.entries) + "none",
            "consumer_role" to setOf("discovery-v1", "orchestrator-v1", "speech-v1"),
            "outcome" to labels(CallOutcome.entries) + setOf("returned", "threw", "lease_lost"),
            "target" to labels(CallTarget.entries),
            "operation" to labels(CallOperation.entries),
        )

        fun labels(values: List<Enum<*>>) = values.map { it.name.lowercase() }.toSet()
    }
}
