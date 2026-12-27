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
import foundry.application.job.JobHandler
import foundry.application.job.JobJoin
import foundry.application.job.JobService
import foundry.application.job.JobStore
import foundry.application.job.JobType
import foundry.application.job.Lease
import foundry.application.job.NewJob
import foundry.application.job.OutboxStore
import foundry.application.job.WorkflowEvents
import foundry.application.stableHash
import org.apache.kafka.common.utils.Utils
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Assertions.assertTrue
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.util.TestPropertyValues
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.ContextConfiguration
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.junit.jupiter.Testcontainers
import tools.jackson.databind.JsonNode
import java.sql.Connection
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * worker 역할의 앱과 실제 PostgreSQL, Kafka. 앱에 handler 가 없으므로 구독과 relay 는 테스트가 직접 만든다.
 * relay 는 DB 전체의 PENDING 을 잡으므로 API 테스트와 database 를 나눈다.
 */
@Target(AnnotationTarget.CLASS)
@Testcontainers
@EnabledWithDockerOrOnCi
@ActiveProfiles("worker")
@Import(Workflow::class, JobJoin::class)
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
class Workflow(
    val jdbc: JdbcClient,
    private val jobs: JobService,
    private val store: JobStore,
    private val outbox: OutboxStore,
    private val transactions: TransactionTemplate,
) {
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

    /** 형제 [a], [b] 와, 둘이 모두 끝나야 열리는 [waiting]. */
    class Dag(val a: Job, val b: Job, val waiting: List<Job>) {
        val next get() = waiting.first()
    }

    /**
     * 운영의 fan-out 이 생기기 전(P2)이라 테스트가 만든다. [Dag.a] 의 명령은 파티션 0, [Dag.b] 는 1 로 간다.
     * [Dag.waiting] 은 id 가 큰 것부터 넣는다. PostgreSQL 이 찾는 순서가 id 순서와 달라진다.
     */
    fun startDag(waiting: Int = 1): Dag = checkNotNull(
        transactions.execute {
            val siblings = List(2) { partition ->
                val id = generateSequence(UUID::randomUUID).first { partitionOf(it) == partition }
                insertReady(id).also {
                    outbox.append(it.type.topicSuffix, it.id.toString(), EventEnvelope.requested(it, it.createdAt))
                }
            }
            // UUID.compareTo 는 부호를 따져 PostgreSQL 의 순서와 다르다
            val next = List(waiting) { UUID.randomUUID() }.sortedByDescending { "$it" }.map(::insertReady)
            next.forEach { jdbc.sql("UPDATE jobs SET status = 'WAITING_DEPENDENCY' WHERE id = ?").param(it.id).update() }
            siblings.flatMap { sibling -> next.map { it to sibling } }.forEach { (job, dependency) ->
                jdbc.sql("INSERT INTO job_dependencies (channel_id, job_id, depends_on_job_id) VALUES (?, ?, ?)")
                    .params(channel, job.id, dependency.id).update()
            }
            Dag(siblings[0], siblings[1], next)
        },
    )

    private fun insertReady(id: UUID): Job =
        store.insertReady(NewJob(id, channel, JobType.DISCOVERY_RUN, emptyMap(), stableHash("$id"), "trace-$id"))

    private fun partitionOf(jobId: UUID) = Utils.toPositive(Utils.murmur2("$jobId".toByteArray())) % 2

    /** 만료된 lease 를 다른 worker 가 가져간 상태(#21). 돌려주는 값이 새 소유자다. */
    fun takeOver(job: AcceptedJob): AcceptedJob {
        val next = AcceptedJob(
            job.id, job.channelId, job.type, job.generation + 1, job.attempt + 1, UUID.randomUUID(), job.traceId, job.input,
            commandEventId = UUID.randomUUID(),
        )
        transactions.execute {
            jdbc.sql("UPDATE job_attempts SET ended_at = clock_timestamp(), outcome = 'LEASE_EXPIRED' WHERE job_id = ?")
                .param(job.id).update()
            jdbc.sql(
                """
                UPDATE jobs SET dispatch_generation = ?, attempt = ?, lease_token = ?, worker_id = 'other',
                    lease_until = clock_timestamp() + INTERVAL '60 seconds'
                WHERE id = ?
                """,
            ).params(next.generation, next.attempt, next.leaseToken, job.id).update()
            jdbc.sql(
                """
                INSERT INTO job_attempts (id, channel_id, job_id, attempt_no, dispatch_generation, worker_id, trace_id)
                VALUES (gen_random_uuid(), ?, ?, ?, ?, 'other', ?)
                """,
            ).params(job.channelId, job.id, next.attempt, next.generation, job.traceId).update()
        }
        return next
    }

    /** [job] 의 행을 [strength] 로 잠그고 [block] 을 부른 뒤 커밋한다. 앱의 연결 풀은 기다리는 쪽이 다 쓸 수 있어 따로 연결한다. */
    fun <T> whileLocked(job: UUID, strength: String = "UPDATE", block: (Connection) -> T): T {
        val (url, user, password) = WorkflowSettings.database.map { it.substringAfter('=') }
        return DriverManager.getConnection(url, user, password).use { connection ->
            connection.autoCommit = false
            connection.createStatement().use { it.executeQuery("SELECT 1 FROM jobs WHERE id = '$job' FOR $strength") }
            block(connection).also { connection.commit() }
        }
    }

    /**
     * 잠금을 기다리는 연결이 [count] 개가 될 때까지 [holder] 로 확인한다.
     * pg_stat_activity 는 트랜잭션 안에서 처음 읽은 값이 유지돼 쓰지 않는다.
     */
    fun awaitBlocked(holder: Connection, count: Int) = holder.createStatement().use { statement ->
        eventually {
            statement.executeQuery("SELECT count(DISTINCT pid) FROM pg_locks WHERE NOT granted")
                .use { it.next() && it.getInt(1) == count }
        }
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

    /** 실행 명령의 ID. */
    fun eventId(job: Job): UUID = eventId(job.id, job.type.requestedEvent)

    /** [job] 이 끝나며 남긴 결과 이벤트의 ID. */
    fun resultId(job: Job): UUID = eventId(job.id, WorkflowEvents.JOB_SUCCEEDED)

    private fun eventId(jobId: UUID, type: String): UUID =
        jdbc.sql("SELECT event_id FROM outbox_events WHERE job_id = ? AND event_type = ?").params(jobId, type)
            .query(UUID::class.java).single()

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

    /** [job] 이 남긴 이벤트의 종류. */
    fun outbox(job: Job): List<String> =
        jdbc.sql("SELECT event_type FROM outbox_events WHERE job_id = ? ORDER BY event_type").param(job.id)
            .query { rs, _ -> rs.getString(1) }.list()

    fun status(job: Job): String = jobRow(job)["status"].asString()

    /** [role] 이 처리한 이벤트별 `outcome` 또는 `reason`. */
    fun inbox(role: String = JobType.DISCOVERY_RUN.consumerRole): Map<UUID, String> =
        jdbc.sql("SELECT event_id, COALESCE(reason, outcome) FROM inbox_events WHERE consumer_role = ?").param(role)
            .query { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getString(2) }.list().toMap()
}

/** 확정한 offset 앞의 모든 이벤트가 [role] 의 inbox 에 있다. 구독을 멈춘 뒤에 부른다. */
fun assertCommittedAreRecorded(env: KafkaEnv, topic: String, role: String, workflow: Workflow) {
    val committed = env.committed(role)
    val recorded = workflow.inbox(role).keys.map { "$it" }
    env.records(topic).filter { it.offset() < committed[it.partition()] }.forEach {
        val eventId = Contracts.json.readTree(it.value())["eventId"].asString()
        assertTrue(eventId in recorded, "${it.partition()}@${it.offset()}")
    }
}

/** 같은 DB 와 [env] 로 [role] 프로세스를 띄운다. 앱에는 handler 가 없으므로 worker 에는 [handler] 를 더한다. */
fun startRole(env: KafkaEnv, role: String, vararg args: String, handler: JobHandler? = null) =
    SpringApplicationBuilder(ContentFoundryApplication::class.java)
        .initializers({ context ->
            if (handler != null) context.beanFactory.registerSingleton("jobHandler", handler)
        })
        .run(
            *WorkflowSettings.database.map { "--$it" }.toTypedArray(),
            "--spring.profiles.active=$role", "--PROVIDER_MODE=fake", "--KAFKA_ENV=${env.name}",
            "--KAFKA_BOOTSTRAP_SERVERS=${env.settings.bootstrapServers}",
            "--PUSH_VAPID_PUBLIC_KEY=", "--PUSH_VAPID_PRIVATE_KEY=", "--PUSH_VAPID_SUBJECT=", *args,
        )

/** 재시도 간격 5초를 두 번 넘겨 기다린다. */
fun eventually(condition: () -> Boolean) = await().atMost(Duration.ofSeconds(30)).until(condition)

/** 받은 작업을 기록하고 [work] 를 한다. */
class RecordingHandler(private val work: (AcceptedJob, Lease) -> Unit = { _, _ -> }) : JobHandler {
    val received = CopyOnWriteArrayList<AcceptedJob>()
    override val type = JobType.DISCOVERY_RUN

    override fun run(job: AcceptedJob, lease: Lease) {
        received += job
        work(job, lease)
    }
}
