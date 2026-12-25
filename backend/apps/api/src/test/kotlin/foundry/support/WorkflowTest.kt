package foundry.support

import foundry.ContentFoundryApplication
import foundry.adapter.security.BcryptPasswordHasher
import foundry.application.auth.Actor
import foundry.application.idempotency.IdempotentRequest
import foundry.application.idempotency.StoredResponse
import foundry.application.job.AcceptedJob
import foundry.application.job.EventEnvelope
import foundry.application.job.Job
import foundry.application.job.JobCommand
import foundry.application.job.JobExecutor
import foundry.application.job.JobService
import foundry.application.job.JobType
import foundry.application.job.OutboxStore
import foundry.application.stableHash
import org.awaitility.Awaitility.await
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.util.TestPropertyValues
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.ContextConfiguration
import org.testcontainers.junit.jupiter.Testcontainers
import tools.jackson.databind.JsonNode
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.reflect.KClass

/**
 * worker 역할의 앱과 실제 PostgreSQL, Kafka. 앱에 실행기가 없으므로 구독과 relay 는 테스트가 직접 만든다.
 * relay 는 DB 전체의 PENDING 을 잡으므로 API 테스트와 database 를 나눈다.
 */
@Target(AnnotationTarget.CLASS)
@Testcontainers
@EnabledWithDockerOrOnCi
@ActiveProfiles("worker")
@Import(Workflow::class)
@ContextConfiguration(initializers = [WorkflowSettings::class])
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
annotation class WorkflowTest

class WorkflowSettings : ApplicationContextInitializer<ConfigurableApplicationContext> {
    override fun initialize(context: ConfigurableApplicationContext) {
        TestPropertyValues.of(database).and("PROVIDER_MODE=fake", "KAFKA_ENV=test")
            .and("KAFKA_BOOTSTRAP_SERVERS=${TestKafka.bootstrapServers}").applyTo(context)
    }

    companion object {
        val database by lazy { TestPostgres.migratedDatabase("workflow") }
    }
}

/** 작업을 접수하고 결과 행을 읽는다. 클래스마다 [reset] 으로 시작한다. */
class Workflow(val jdbc: JdbcClient, private val jobs: JobService, private val outbox: OutboxStore) {
    private lateinit var actor: Actor
    private lateinit var channel: UUID

    fun reset() {
        jdbc.sql("TRUNCATE jobs, job_dependencies, job_attempts, outbox_events, inbox_events").update()
        val user = jdbc.addUser(BcryptPasswordHasher())
        channel = UUID.randomUUID()
        jdbc.sql("INSERT INTO channels (id, slug, locale, zone_id) VALUES (?, ?, 'ko-KR', 'Asia/Seoul')")
            .params(channel, randomSlug()).update()
        jdbc.addMember(channel, user, "OWNER")
        actor = Actor(user.id, user.loginId, admin = false)
    }

    /** API 와 같은 유스케이스로 접수한다. 작업과 outbox 가 커밋된 뒤 돌아온다. */
    fun startRun(): Job {
        lateinit var accepted: Job
        val request = IdempotentRequest("startDiscoveryRun", randomKey(), stableHash("test"))
        jobs.startDiscoveryRun(actor, channel, request, "trace-${UUID.randomUUID()}") { job ->
            accepted = job
            StoredResponse(202, "{}")
        }
        return accepted
    }

    /** 작업이 없는 이벤트. */
    fun addEvent(topic: String): UUID {
        val event = EventEnvelope(
            eventId = UUID.randomUUID(), eventType = "CHANNEL_CREATED", occurredAt = Instant.now(), traceId = "trace",
            channelId = channel, aggregateType = "CHANNEL", aggregateId = channel, subjectVersion = 0,
            jobId = null, dispatchGeneration = null,
        )
        outbox.append(topic, channel.toString(), event)
        return event.eventId
    }

    fun command(job: Job) = JobCommand(
        eventId(job), job.traceId, job.channelId, job.subjectVersion, job.id, job.dispatchGeneration, job.type,
    )

    fun eventId(job: Job): UUID =
        jdbc.sql("SELECT event_id FROM outbox_events WHERE job_id = ?").param(job.id).query(UUID::class.java).single()

    fun envelope(job: Job): String = envelope(eventId(job))

    fun envelope(eventId: UUID): String =
        jdbc.sql("SELECT envelope::text FROM outbox_events WHERE event_id = ?").param(eventId)
            .query(String::class.java).single()

    fun outboxStatus(eventId: UUID): String =
        jdbc.sql("SELECT status FROM outbox_events WHERE event_id = ?").param(eventId).query(String::class.java).single()

    /** 기다리지 않고 만료를 만든다. */
    fun expireClaims() {
        jdbc.sql("UPDATE outbox_events SET relay_lease_until = CURRENT_TIMESTAMP - INTERVAL '1 second' WHERE relay_token IS NOT NULL")
            .update()
    }

    fun jobRow(job: Job): JsonNode = Contracts.json.readTree(
        jdbc.sql("SELECT to_jsonb(j) FROM jobs j WHERE id = ?").param(job.id).query(String::class.java).single(),
    )

    fun attempts(job: Job): Int = jdbc.count("job_attempts WHERE job_id = ?", job.id)

    /** 이벤트별 `outcome` 또는 `reason`. */
    fun inbox(): Map<UUID, String> =
        jdbc.sql("SELECT event_id, COALESCE(reason, outcome) FROM inbox_events WHERE consumer_role = 'discovery-v1'")
            .query { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getString(2) }.list().toMap()
}

/** 같은 DB 와 [env] 로 [role] 프로세스를 띄운다. [beans] 는 앱에 더할 빈이다. */
fun startRole(env: KafkaEnv, role: String, vararg args: String, beans: List<KClass<*>> = emptyList()) =
    SpringApplicationBuilder(ContentFoundryApplication::class.java, *beans.map { it.java }.toTypedArray())
        .run(
            *WorkflowSettings.database.map { "--$it" }.toTypedArray(),
            "--spring.profiles.active=$role", "--PROVIDER_MODE=fake", "--KAFKA_ENV=${env.name}",
            "--KAFKA_BOOTSTRAP_SERVERS=${env.settings.bootstrapServers}", *args,
        )

/** 재시도 간격 5초를 두 번 넘겨 기다린다. */
fun eventually(condition: () -> Boolean) = await().atMost(Duration.ofSeconds(30)).until(condition)

/** 넘겨받은 작업을 기록만 한다. */
class RecordingExecutor : JobExecutor {
    val submitted = CopyOnWriteArrayList<AcceptedJob>()
    override val type = JobType.DISCOVERY_RUN

    override fun submit(job: AcceptedJob) {
        submitted += job
    }
}
