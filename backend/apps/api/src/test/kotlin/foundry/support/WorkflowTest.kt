package foundry.support

import foundry.ContentFoundryApplication
import foundry.domainlayer.auth.adapter.out.security.BcryptPasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.conversation.application.service.ResearchHandler
import foundry.domainlayer.discovery.application.service.DiscoveryHandler
import foundry.domainlayer.job.adapter.`in`.kafka.DeadLetter
import foundry.domainlayer.job.adapter.`in`.kafka.JobCommandContainers
import foundry.domainlayer.job.application.port.out.AutoPauseCauses
import foundry.domainlayer.job.application.port.out.JobHandler
import foundry.domainlayer.job.application.port.out.JobStore
import foundry.domainlayer.job.application.port.out.Lease
import foundry.domainlayer.job.application.port.out.OutboxStore
import foundry.domainlayer.job.application.port.out.ProductionPauseStore
import foundry.domainlayer.job.application.service.AutoPause
import foundry.domainlayer.job.application.service.JobJoin
import foundry.domainlayer.job.application.service.JobRecovery
import foundry.domainlayer.job.application.service.JobService
import foundry.domainlayer.job.domain.model.AcceptedJob
import foundry.domainlayer.job.domain.model.EventEnvelope
import foundry.domainlayer.job.domain.model.Job
import foundry.domainlayer.job.domain.model.JobCommand
import foundry.domainlayer.job.domain.model.JobType
import foundry.domainlayer.job.domain.model.NewJob
import foundry.domainlayer.job.domain.model.WorkflowEvents
import foundry.domainlayer.production.application.service.SceneAssetHandler
import foundry.domainlayer.provider.application.port.out.ProviderPort
import foundry.domainlayer.search.application.port.out.PagePort
import foundry.domainlayer.search.application.port.out.SearchPort
import foundry.domainlayer.speech.application.service.NarrationLineHandler
import foundry.domainlayer.text.application.port.out.TextPort
import foundry.global.audit.AuditStore
import foundry.global.hash.stableHash
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.StoredResponse
import org.apache.kafka.common.utils.Utils
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.beans.factory.support.BeanDefinitionRegistry
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.util.TestPropertyValues
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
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
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * worker 역할의 앱과 실제 PostgreSQL, Kafka. 운영의 handler 는 빼므로 구독과 relay 는 테스트가 직접 만든다.
 * relay 는 DB 전체의 PENDING 을 잡으므로 API 테스트와 database 를 나눈다.
 */
@Target(AnnotationTarget.CLASS)
@Testcontainers
@EnabledWithDockerOrOnCi
@ActiveProfiles("worker")
@Import(Workflow::class, JobJoin::class, RecoveryBeans::class)
@ContextConfiguration(initializers = [WorkflowSettings::class])
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
annotation class WorkflowTest

class WorkflowSettings : ApplicationContextInitializer<ConfigurableApplicationContext> {
    override fun initialize(context: ConfigurableApplicationContext) {
        TestPropertyValues.of(database)
            .and("PROVIDER_MODE=fake", "KAFKA_ENV=test", "WORKER_TYPES=", "RENDER_WORKER_DIR=", "RESEARCH_RUN_ON=", "RESEARCH_JOB_ACCEPT=")
            .and("KAFKA_BOOTSTRAP_SERVERS=${TestKafka.bootstrapServers}").and(NO_STORAGE).applyTo(context)
        context.withoutOwnHandlers()
    }

    companion object {
        val database by lazy { TestPostgres.migratedDatabase("workflow") }

        /** 빈 값도 넘겨야 backend/.env 의 값을 덮는다. */
        val NO_STORAGE = listOf("STORAGE_ENDPOINT=", "STORAGE_BUCKET=", "STORAGE_ACCESS_KEY=", "STORAGE_SECRET_KEY=")
    }
}

/**
 * 운영의 handler 를 뺀다. 시험은 그 작업 종류로 workflow 를 확인하므로, 두면 그 작업을 먼저 가져간다.
 * 정의가 모두 모인 뒤에 도는 후처리기라 앱에 끄는 설정을 만들지 않아도 된다. 시험이 넣은 handler 는 남기려고 클래스를 적는다.
 */
private fun ConfigurableApplicationContext.withoutOwnHandlers() = addBeanFactoryPostProcessor { factory ->
    listOf(DiscoveryHandler::class.java, NarrationLineHandler::class.java, SceneAssetHandler::class.java, ResearchHandler::class.java)
        .flatMap { factory.getBeanNamesForType(it, false, false).toList() }
        .forEach((factory as BeanDefinitionRegistry)::removeBeanDefinition)
}

/** worker 역할의 앱에는 없는 복구와 자동 정지. 결합 유예는 운영 설정과 같다. */
class RecoveryBeans {
    @Bean
    fun autoPause(causes: AutoPauseCauses, pauses: ProductionPauseStore, audit: AuditStore) = AutoPause(causes, pauses, audit)

    @Bean
    fun jobRecovery(jobs: JobStore, outbox: OutboxStore) = JobRecovery(jobs, outbox, joinGrace = Duration.ofMinutes(5))
}

/** 작업을 접수하고 결과 행을 읽는다. 클래스마다 [reset] 으로 시작한다. */
class Workflow(
    val jdbc: JdbcClient,
    private val jobs: JobService,
    private val store: JobStore,
    private val outbox: OutboxStore,
    private val transactions: TransactionTemplate,
) {
    lateinit var actor: Actor
        private set
    lateinit var channel: UUID
        private set

    fun reset() {
        // discovery_runs 가 jobs 를 가리켜 TRUNCATE 는 비어 있어도 거절된다
        val tables = listOf("outbox_events", "inbox_events", "job_attempts", "job_dependencies", "jobs")
        val results = listOf("renders", "scene_assets", "scene_regenerations", "research_runs")
        transactions.executeWithoutResult {
            // 앞 시험이 늦게 커밋하는 행까지 기다렸다가 지운다
            jdbc.sql("LOCK TABLE ${(results + tables).joinToString()} IN ACCESS EXCLUSIVE MODE").update()
            // 만든 결과는 지울 수 없는 기록이라 트리거를 끈 동안에만 지운다. 남기면 가리키는 작업을 지우지 못한다
            jdbc.sql("SET LOCAL session_replication_role = replica").update()
            results.forEach { jdbc.sql("DELETE FROM $it").update() }
            jdbc.sql("SET LOCAL session_replication_role = origin").update()
            tables.forEach { jdbc.sql("DELETE FROM $it").update() }
        }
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
     * 운영에서 의존 작업을 접수하는 저장소로 만든다. [Dag.a] 의 명령은 파티션 0, [Dag.b] 는 1 로 간다.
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
            val next = List(waiting) { UUID.randomUUID() }.sortedByDescending { "$it" }
                .map { store.insertAfter(newJob(it), siblings.map(Job::id).toSet()) }
            Dag(siblings[0], siblings[1], next)
        },
    )

    /** [before] 를 기다리는 작업을 넣고, 커밋하기 전에 [beforeCommit] 을 부른다. */
    fun <T> insertAfter(before: Job, beforeCommit: () -> T): Pair<Job, T> = checkNotNull(
        transactions.execute { store.insertAfter(newJob(UUID.randomUUID()), setOf(before.id)) to beforeCommit() },
    )

    private fun insertReady(id: UUID): Job = store.insertReady(newJob(id))

    private fun newJob(id: UUID) = NewJob(id, channel, JobType.DISCOVERY_RUN, mapOf("requestId" to "$id"), "trace-$id")

    private fun partitionOf(jobId: UUID) = Utils.toPositive(Utils.murmur2("$jobId".toByteArray())) % 2

    /** 기다리지 않고 lease 만료를 만든다. 실행 중이 아니면 바꾸지 않는다. */
    fun expireLease(job: Job) = change(job, "lease_until = clock_timestamp() - INTERVAL '1 second'", "status = 'RUNNING'")

    /** 실행 중이 아니면 null. */
    fun leaseUntil(job: Job): Instant? =
        jdbc.sql("SELECT lease_until FROM jobs WHERE id = ?").param(job.id)
            .query { rs, _ -> rs.getObject(1, OffsetDateTime::class.java)?.toInstant() }.list().single()

    /** lease 를 재는 DB 의 시각. */
    fun now(): Instant =
        jdbc.sql("SELECT clock_timestamp()").query { rs, _ -> rs.getObject(1, OffsetDateTime::class.java).toInstant() }.single()

    /** 기다리지 않고 다시 시도할 시각을 만든다. */
    fun makeDue(job: Job) = change(job, "next_run_at = clock_timestamp()", "status = 'RETRY_WAIT'")

    /** [job] 이 끝난 지 [minutes] 분이 지났다. */
    fun finishedAgo(job: Job, minutes: Int) =
        change(job, "updated_at = clock_timestamp() - INTERVAL '$minutes minutes'", "status = 'SUCCEEDED'")

    fun change(job: Job, set: String, condition: String = "true"): Int =
        jdbc.sql("UPDATE jobs SET $set WHERE id = ? AND $condition").param(job.id).update()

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

    fun command(job: Job, generation: Int = 1) = JobCommand(
        eventId(job, generation), job.traceId, job.channelId, job.subjectVersion, job.id, generation, job.type,
    )

    /** 지금까지 나온 모든 실행 명령. */
    fun commands(job: Job): List<JobCommand> =
        jdbc.sql("SELECT dispatch_generation FROM outbox_events WHERE job_id = ? AND event_type = ? ORDER BY dispatch_generation")
            .params(job.id, job.type.requestedEvent).query { rs, _ -> command(job, rs.getInt(1)) }.list()

    /** [generation] 번째 실행 명령의 ID. */
    fun eventId(job: Job, generation: Int = 1): UUID =
        jdbc.sql("SELECT event_id FROM outbox_events WHERE job_id = ? AND event_type = ? AND dispatch_generation = ?")
            .params(job.id, job.type.requestedEvent, generation).query(UUID::class.java).single()

    /** [job] 이 끝나며 남긴 결과 이벤트의 ID. 여러 번 실행해도 하나뿐이다. */
    fun resultId(job: Job, type: String = WorkflowEvents.JOB_SUCCEEDED): UUID =
        jdbc.sql("SELECT event_id FROM outbox_events WHERE job_id = ? AND event_type = ?").params(job.id, type)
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

    /** 시도 순서대로다. 실행 중이면 null. */
    fun outcomes(job: Job): List<String?> =
        jdbc.sql("SELECT outcome FROM job_attempts WHERE job_id = ? ORDER BY attempt_no").param(job.id)
            .query { rs, _ -> rs.getString(1) }.list()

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

/**
 * 같은 DB 와 [env] 로 [role] 프로세스를 띄운다. worker 에는 운영의 handler 를 빼고 [handler] 를 더한다.
 *
 * @param provider 주면 운영의 handler 를 그대로 두고 공급사만 이것으로 바꾼다
 * @param text [provider] 와 같다. 글 공급사와, 그것이 쓰는 검색과 원문 읽기를 함께 바꾼다
 */
fun startRole(
    env: KafkaEnv, role: String, vararg args: String, handler: JobHandler? = null, provider: ProviderPort? = null,
    text: ResearchingText? = null,
): ConfigurableApplicationContext {
    val defaults = (WorkflowSettings.database + WorkflowSettings.NO_STORAGE).map { "--$it" } + listOf(
        "--spring.profiles.active=$role", "--PROVIDER_MODE=fake", "--KAFKA_ENV=${env.name}", "--WORKER_TYPES=",
        "--RENDER_WORKER_DIR=", "--RESEARCH_RUN_ON=", "--RESEARCH_JOB_ACCEPT=", "--TEXT_PROVIDER=fake", "--SEARCH_PROVIDER=fake",
        "--KAFKA_BOOTSTRAP_SERVERS=${env.settings.bootstrapServers}",
        "--PUSH_VAPID_PUBLIC_KEY=", "--PUSH_VAPID_PRIVATE_KEY=", "--PUSH_VAPID_SUBJECT=",
    )
    // 같은 이름을 두 번 넘기면 쉼표로 합쳐지므로 뒤의 값만 남긴다
    val merged = (defaults + args).associateBy { it.substringBefore('=') }.values
    return SpringApplicationBuilder(ContentFoundryApplication::class.java)
        .initializers({ context ->
            if (provider == null && text == null) context.withoutOwnHandlers()
            else context.beanFactory.addBeanPostProcessor(Replacing(provider, text))
            if (handler != null) context.beanFactory.registerSingleton("jobHandler", handler)
        })
        .run(*merged.toTypedArray())
}

private class Replacing(private val provider: ProviderPort?, private val text: ResearchingText?) : BeanPostProcessor {
    override fun postProcessAfterInitialization(bean: Any, beanName: String): Any = when (bean) {
        is ProviderPort -> provider
        is TextPort -> text
        is SearchPort -> text?.web?.search
        is PagePort -> text?.web?.pages
        else -> null
    } ?: bean
}

/** 결함이 있는 레코드를 보내지 않는 테스트의 DLT. */
val noDeadLetters: DeadLetter = { record, _, field -> error("결함이 있는 레코드입니다: ${record.offset()} $field") }

/** worker 가 맡은 파티션. */
fun ConfigurableApplicationContext.partitions(): List<Int> =
    getBean(JobCommandContainers::class.java).containers.flatMap { it.assignedPartitions.orEmpty() }.map { it.partition() }

/** 같은 DB 로 API 를 띄운다. 지표는 빈 포트에 연다. */
fun <T> startWorkflowApi(vararg settings: String, check: (ConfigurableApplicationContext) -> T): T =
    startApi(*WorkflowSettings.database.toTypedArray(), "METRICS_PORT=0", *settings, check = check)

/** 앱이 연 HTTP 포트. */
val ConfigurableApplicationContext.apiPort: Int
    get() = checkNotNull(environment.getProperty("local.server.port", Int::class.java))

/** API 로 접수한 작업의 ID. */
fun TestSession.startRun(port: Int, channel: UUID): UUID {
    val response = startDiscovery(port, this, channel)
    assertEquals(202, response.statusCode(), response.body())
    return UUID.fromString(Contracts.json.readTree(response.body())["jobId"].asString())
}

/** 재시도 간격 5초를 두 번 넘겨 기다린다. */
fun eventually(condition: () -> Boolean) = await().atMost(Duration.ofSeconds(30)).until(condition)

/** 받은 작업을 기록하고 [work] 를 한다. */
class RecordingHandler(
    override val type: JobType = JobType.DISCOVERY_RUN,
    private val work: (AcceptedJob, Lease) -> Unit = { _, _ -> },
) : JobHandler {
    val received = CopyOnWriteArrayList<AcceptedJob>()

    override fun run(job: AcceptedJob, lease: Lease) {
        received += job
        work(job, lease)
    }
}
