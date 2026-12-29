package foundry.domainlayer.job.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.job.domain.model.JobStatus
import foundry.support.Contracts
import foundry.support.PostgresApiTest
import foundry.support.TestSession
import foundry.support.TestUser
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.concurrently
import foundry.support.count
import foundry.support.errorWithoutTraceId
import foundry.support.newChannel
import foundry.support.randomKey
import foundry.support.request
import foundry.support.startDiscovery
import foundry.support.whileFailing
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import tools.jackson.databind.JsonNode
import java.net.http.HttpResponse
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID

/** 발굴 접수와 작업 조회. P1-12, P1-15 의 작업 부분, P1-23 */
@PostgresApiTest
class JobAcceptPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
) {
    private lateinit var owner: TestUser
    private lateinit var session: TestSession
    private lateinit var channel: UUID
    private val key = randomKey()

    @BeforeEach
    fun createChannel() {
        owner = jdbc.addUser(passwords, admin = true)
        session = owner.openSession(port)
        channel = newChannel(port, session)
    }

    @Test
    fun `accepted run is stored with its command and audit record`() {
        val response = start()
        val jobId = response.acceptedJob()
        assertCommitted(1)

        val job = row("SELECT to_jsonb(j) FROM jobs j WHERE id = ?", jobId)
        assertEquals(
            mapOf(
                "channel_id" to "$channel", "subject_type" to "CHANNEL", "subject_id" to "$channel",
                "type" to "DISCOVERY_RUN", "status" to "READY",
            ),
            listOf("channel_id", "subject_type", "subject_id", "type", "status").associateWith { job[it].asString() },
        )
        assertEquals(
            listOf(0, 0, 1),
            listOf("subject_version", "attempt", "dispatch_generation").map { job[it].asInt() },
        )
        assertEquals(1, jdbc.count("idempotent_requests WHERE id = CAST(? AS uuid)", job.at("/input/requestId").asString()))

        val event = row("SELECT to_jsonb(o) FROM outbox_events o WHERE job_id = ?", jobId)
        assertEquals(
            listOf("job.discovery.v1", "$jobId", "DISCOVERY_RUN_REQUESTED", "PENDING"),
            listOf("topic_suffix", "partition_key", "event_type", "status").map { event[it].asString() },
        )
        val schema = Contracts.read("kafka/event-envelope-v1.schema.json")
        val envelope = event["envelope"]
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.schema(schema), envelope))
        assertEquals(schema["required"].values().map { it.asString() }.toSet(), envelope.propertyNames().toSet())
        assertEquals(job["dispatch_generation"].asInt(), envelope["dispatchGeneration"].asInt())
        // 봉투의 시각은 앱 시계가 아니라 작업의 DB 시각이다
        val createdAt = OffsetDateTime.parse(job["created_at"].asString()).toInstant()
        assertEquals(createdAt, Instant.parse(envelope["occurredAt"].asString()))

        val audit = row("SELECT to_jsonb(a) FROM audit_log a WHERE entity_id = ?", jobId)
        assertEquals(
            listOf("JOB_REQUESTED", "JOB", "${owner.id}", "$channel"),
            listOf("action", "entity_type", "actor_id", "channel_id").map { audit[it].asString() },
        )
        val traces = listOf(job["trace_id"], envelope["traceId"], audit["trace_id"]).map { it.asString() }
        assertEquals(1, traces.toSet().size, traces.toString())
    }

    @Test
    fun `same key returns the first response even after the job moved on`() {
        val first = start()
        val jobId = first.acceptedJob()
        jdbc.sql("UPDATE jobs SET status = 'SUCCEEDED' WHERE id = ?").param(jobId).update()

        val again = start()
        assertEquals(202, again.statusCode())
        assertEquals(first.body(), again.body())
        assertEquals(first.location(), again.location())
        assertCommitted(1)
    }

    @Test
    fun `another key or another channel is another run`() {
        val other = newChannel(port, session)
        val runs = listOf(start(), start(key = randomKey()), start(channel = other)).map { it.acceptedJob() }
        assertEquals(3, runs.toSet().size)
        assertCommitted(2)
        assertCommitted(1, channel = other)
    }

    @Test
    fun `concurrent requests with one key commit one job`() {
        // 연결 풀(4)보다 많이 보낸다
        val responses = concurrently(8) { start() }
        assertEquals(1, responses.map { it.acceptedJob() }.toSet().size)
        assertEquals(1, responses.map { it.body() }.toSet().size)
        assertCommitted(1)
    }

    @Test
    fun `concurrent requests with different keys commit one job each`() {
        val responses = concurrently(8) { start(key = randomKey()) }
        assertEquals(8, responses.map { it.acceptedJob() }.toSet().size)
        assertCommitted(8)
    }

    /** P1-23. 행을 쓴 직후 실패시켜, 그 행과 앞에서 쓴 행이 함께 사라지는지 본다. */
    @ParameterizedTest
    @CsvSource(
        "INSERT, idempotent_requests",
        "INSERT, jobs",
        "INSERT, outbox_events",
        "INSERT, audit_log",
        // 응답을 저장하는 마지막 쓰기
        "UPDATE, idempotent_requests",
    )
    fun `failure of any write leaves nothing and the key can be reused`(event: String, table: String) {
        jdbc.whileFailing(event, table, "NEW.channel_id = '$channel'") {
            assertError(500, "INTERNAL_ERROR", start())
        }
        assertCommitted(0)
        start().acceptedJob()
        assertCommitted(1)
    }

    @Test
    fun `job shows its state and attempts`() {
        val jobId = start().acceptedJob()
        val created = getJob(jobId)
        assertEquals("READY", created["status"].asString())
        assertEquals(0, created["attempts"].size())
        assertTrue(created["nextRunAt"].isNull && created["lastErrorCode"].isNull)

        jdbc.sql(
            """
            INSERT INTO job_attempts
                (id, channel_id, job_id, attempt_no, dispatch_generation, worker_id, trace_id, ended_at, outcome)
            VALUES (?, ?, ?, 2, 2, 'worker-1', 'trace', NULL, NULL), (?, ?, ?, 1, 1, 'worker-1', 'trace', now(), 'FAILED')
            """,
        ).params(UUID.randomUUID(), channel, jobId, UUID.randomUUID(), channel, jobId).update()
        jdbc.sql("UPDATE jobs SET status = 'RETRY_WAIT', attempt = 2, last_error_code = 'TIMEOUT' WHERE id = ?")
            .param(jobId).update()

        val job = getJob(jobId)
        assertEquals(listOf("RETRY_WAIT", "TIMEOUT"), listOf(job["status"], job["lastErrorCode"]).map { it.asString() })
        assertTrue(job["nextRunAt"].isString)
        val attempts = job["attempts"].values()
        assertEquals(listOf(1, 2), attempts.map { it["attemptNo"].asInt() })
        assertEquals(listOf(false, true), attempts.map { it["endedAt"].isNull && it["outcome"].isNull })
    }

    @Test
    fun `code knows every state the database allows`() {
        val check = jdbc.sql("SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = 'jobs_status'")
            .query(String::class.java).single()
        val states = Regex("'([A-Z_]+)'").findAll(check).map { it.groupValues[1] }.toSet()
        assertEquals(JobStatus.entries.map { it.name }.toSet(), states)
    }

    /** P1-15. 관리자여도 멤버가 아니면 남의 채널과 없는 채널을 구분할 수 없다. */
    @Test
    fun `other channels and their jobs look like missing ones`() {
        val jobId = start().acceptedJob()
        val stranger = jdbc.addUser(passwords, admin = true)
        val theirs = stranger.openSession(port)

        val jobs = listOf(jobId, UUID.randomUUID()).map { request(port, "GET", "/api/v1/jobs/$it", *theirs.headers) }
        val runs = listOf(channel, UUID.randomUUID()).map { startDiscovery(port, theirs, it) }
        (jobs + runs).forEach { assertError(404, "RESOURCE_NOT_FOUND", it) }
        assertEquals(1, (jobs + runs).map(::errorWithoutTraceId).toSet().size)

        assertCommitted(1)
        assertEquals(0, jdbc.count("idempotent_requests WHERE actor_id = ?", stranger.id))
    }

    @ParameterizedTest
    @CsvSource("VIEWER, 403", "EDITOR, 202", "REVIEWER, 202")
    fun `role decides who starts a run and every member reads jobs`(role: String, status: Int) {
        val jobId = start().acceptedJob()
        val member = jdbc.addUser(passwords)
        jdbc.addMember(channel, member, role)
        val theirs = member.openSession(port)

        val response = startDiscovery(port, theirs, channel)
        if (status == 403) assertError(403, "CHANNEL_ACCESS_DENIED", response) else response.acceptedJob()
        assertCommitted(if (status == 403) 1 else 2)
        assertEquals("$jobId", getJob(jobId, theirs)["jobId"].asString())
    }

    /** 저장된 응답이 있어도 권한을 먼저 본다. */
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `lost permission hides the stored response`(removed: Boolean) {
        val jobId = start().acceptedJob()
        val change = if (removed) "DELETE FROM channel_members" else "UPDATE channel_members SET role = 'VIEWER'"
        jdbc.sql("$change WHERE channel_id = ? AND user_id = ?").params(channel, owner.id).update()

        val again = start()
        val job = request(port, "GET", "/api/v1/jobs/$jobId", *session.headers)
        if (removed) {
            assertError(404, "RESOURCE_NOT_FOUND", again)
            assertError(404, "RESOURCE_NOT_FOUND", job)
        } else {
            assertError(403, "CHANNEL_ACCESS_DENIED", again)
            assertEquals(200, job.statusCode())
        }
        assertCommitted(1)
    }

    /** 본문은 읽지 않으므로 해시에도 들어가지 않는다. */
    @Test
    fun `request body is ignored`() {
        val path = "/api/v1/channels/$channel/discovery-runs"
        val headers = arrayOf(*session.headers, "Idempotency-Key", key)
        val first = request(port, "POST", path, *headers, body = """{"limit":10}""")
        first.acceptedJob()
        assertEquals(first.body(), start().body())
        assertNotEquals(first.body(), start(key = randomKey()).body())
    }

    private fun start(channel: UUID = this.channel, key: String = this.key) = startDiscovery(port, session, channel, key)

    private fun getJob(jobId: UUID, session: TestSession = this.session): JsonNode {
        val response = request(port, "GET", "/api/v1/jobs/$jobId", *session.headers)
        assertEquals(200, response.statusCode(), response.body())
        val body = Contracts.json.readTree(response.body())
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema("Job"), body))
        return body
    }

    /** 202 응답이 계약과 같은지 보고 작업 ID 를 돌려준다. */
    private fun HttpResponse<String>.acceptedJob(): UUID {
        assertEquals(202, statusCode(), body())
        val accepted = Contracts.json.readTree(body())
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema("JobAccepted"), accepted))
        val jobId = accepted["jobId"].asString()
        assertEquals("READY", accepted["status"].asString())
        assertEquals("/api/v1/jobs/$jobId", accepted["statusUrl"].asString())
        assertEquals("/api/v1/jobs/$jobId", location())
        return UUID.fromString(jobId)
    }

    private fun HttpResponse<String>.location() = headers().firstValue("Location").orElse(null)

    /** 작업과 outbox, 감사, 멱등 기록은 항상 같은 수다. */
    private fun assertCommitted(count: Int, channel: UUID = this.channel) {
        val rows = listOf(
            "jobs WHERE channel_id = ?",
            "outbox_events WHERE channel_id = ?",
            "audit_log WHERE channel_id = ? AND action = 'JOB_REQUESTED'",
            "idempotent_requests WHERE channel_id = ? AND response_status = 202",
        ).associateWith { jdbc.count(it, channel) }
        assertEquals(rows.mapValues { count }, rows)
        assertEquals(count, jdbc.count("idempotent_requests WHERE channel_id = ?", channel))
    }

    /** 한 행을 JSON 으로 읽는다. */
    private fun row(sql: String, id: UUID): JsonNode =
        Contracts.json.readTree(jdbc.sql(sql).param(id).query(String::class.java).single())
}
