package foundry.domainlayer.job.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.content.application.service.ScriptApprovals
import foundry.domainlayer.job.adapter.out.persistence.listSql
import foundry.domainlayer.job.application.port.out.InboxStore
import foundry.domainlayer.job.application.port.out.JobStore
import foundry.domainlayer.job.application.port.out.OutboxStore
import foundry.domainlayer.job.application.port.out.ProductionPauseStore
import foundry.domainlayer.job.domain.model.AcceptResult
import foundry.domainlayer.job.domain.model.JobCommand
import foundry.domainlayer.job.domain.model.JobProblem
import foundry.domainlayer.job.domain.model.JobType
import foundry.domainlayer.job.domain.model.PermanentJobException
import foundry.domainlayer.job.domain.model.RetryableJobException
import foundry.support.PostgresApiTest
import foundry.support.ReviewedScript
import foundry.support.TestSession
import foundry.support.TestUser
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.errorWithoutTraceId
import foundry.support.json
import foundry.support.newChannel
import foundry.support.request
import foundry.support.startRun
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.ApplicationContext
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID

/** 채널의 작업 목록. P1-15 의 채널 경계 */
@PostgresApiTest
class JobListPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val beans: ApplicationContext,
) {
    private lateinit var owner: TestUser
    private lateinit var session: TestSession
    private lateinit var channel: UUID

    @BeforeEach
    fun createChannel() {
        owner = jdbc.addUser(passwords, admin = true)
        session = owner.openSession(port)
        channel = newChannel(port, session)
    }

    /** 같은 시각에 만든 작업은 ID 로 갈라, 쪽을 넘겨도 빠지거나 겹치지 않는다. */
    @Test
    fun `pages go back in time and share a moment by id`() {
        val runs = List(5) { session.startRun(port, channel) }
        val sameTime = runs.drop(3)
        sameTime.forEach { jdbc.sql("UPDATE jobs SET created_at = '2026-12-01T00:00:00.123456Z' WHERE id = ?").param(it).update() }
        val expected = runs.take(3).reversed() + sameTime.sortedByDescending { "$it" }
        assertEquals(expected.map { "$it" }, list().ids())

        val pages = generateSequence(list("limit=2")) { page ->
            page["nextCursor"].takeUnless { it.isNull }?.let { list("limit=2&cursor=${it.asString()}") }
        }.toList()
        assertEquals(listOf(2, 2, 1), pages.map { it["items"].size() })
        assertEquals(expected.map { "$it" }, pages.flatMap { it.ids() })
        assertTrue(list("limit=5")["nextCursor"].isNull)
    }

    @Test
    fun `status and content narrow the list together`() {
        val run = session.startRun(port, channel)
        val script = script()
        val first = script.edit()
        val old = script.start(first, script.decide(first))
        val second = script.edit()
        val current = script.start(second, script.decide(second))
        val other = script().let { it to it.edit() }.let { (script, revision) -> script.start(revision, script.decide(revision)) }
        jdbc.sql("UPDATE jobs SET status = 'BLOCKED' WHERE id = ?").param(old.id).update()

        assertEquals(listOf(other.id, current.id, old.id, run).map { "$it" }, list().ids())
        // 지난 revision 의 작업도 이 콘텐츠의 작업이다
        assertEquals(listOf(current.id, old.id).map { "$it" }, list("contentId=${script.content}").ids())
        assertEquals(listOf("${old.id}"), list("status=BLOCKED").ids())
        assertEquals(listOf("${current.id}"), list("status=READY&contentId=${script.content}").ids())
        assertEquals(emptyList<String>(), list("status=FAILED").ids())
        assertEquals(emptyList<String>(), list("contentId=${UUID.randomUUID()}").ids())
        // 콘텐츠의 작업은 그 콘텐츠의 주제로 거르면 나오지 않는다
        assertEquals(emptyList<String>(), list("topicId=${script.topic}").ids())

        val items = list().items().associateBy { it["jobId"].asString() }
        fun target(id: UUID) = listOf("subjectType", "contentId", "revisionId").map { name ->
            items.getValue("$id")[name].takeUnless { it.isNull }?.asString()
        }
        assertEquals(listOf("CHANNEL", null, null), target(run))
        assertEquals(listOf("REVISION", "${script.content}", "${second.id}"), target(current.id))
    }

    /** P1-15. 다른 채널의 콘텐츠는 없는 콘텐츠와 같게 빈 목록이고, 멤버가 아닌 채널은 없는 채널과 같은 404 다. */
    @Test
    fun `another channel shows nothing of its own`() {
        val theirs = newChannel(port, session)
        val script = script(theirs)
        val revision = script.edit()
        script.start(revision, script.decide(revision))
        assertEquals(1, list("contentId=${script.content}", channel = theirs)["items"].size())
        assertEquals(emptyList<String>(), list("contentId=${script.content}").ids())

        val viewer = jdbc.addUser(passwords).also { jdbc.addMember(channel, it, "VIEWER") }.openSession(port)
        assertEquals(0, list(session = viewer)["items"].size())
        val foreign = response("", viewer, theirs)
        val missing = response("", viewer, UUID.randomUUID())
        assertError(404, "RESOURCE_NOT_FOUND", foreign)
        assertEquals(errorWithoutTraceId(missing), errorWithoutTraceId(foreign))
        assertEquals(missing.headers().map().keys, foreign.headers().map().keys)
    }

    /** 실패한 이유는 코드로만 답한다. 목록과 상세가 같은 모양이다. */
    @Test
    fun `attempts carry error codes and never the message of a failure`() {
        val job = session.startRun(port, channel)
        val quiet = session.startRun(port, channel)
        fail(job, generation = 1)
        jdbc.sql("UPDATE jobs SET status = 'READY', dispatch_generation = 2, next_run_at = now() WHERE id = ?").param(job).update()
        val problems = listOf(JobProblem("SCENE_VOICE_MISSING", 3), JobProblem("VIDEO_SILENT"))
        fail(job, generation = 2, PermanentJobException("INPUT_REJECTED", IllegalStateException("비밀 응답"), problems))
        val listed = list().items().associateBy { it["jobId"].asString() }
        val attempts = listed.getValue("$job")["attempts"].values()
        assertEquals(listOf("1 RETRYABLE_ERROR TEMPORARY", "2 PERMANENT_ERROR INPUT_REJECTED"), attempts.map {
            listOf("attemptNo", "outcome", "errorCode").joinToString(" ") { name -> it[name].asString() }
        })
        // 이유를 나눠 적지 않은 시도는 빈 배열이다(P3-59)
        assertEquals(
            listOf("[]", """[{"code":"VIDEO_SILENT","sceneNo":null},{"code":"SCENE_VOICE_MISSING","sceneNo":3}]"""),
            attempts.map { it["problems"].toString() },
        )
        assertEquals("INPUT_REJECTED", listed.getValue("$job")["lastErrorCode"].asString())
        assertEquals(0, listed.getValue("$quiet")["attempts"].size())
        assertFalse("비밀" in listed.toString(), listed.toString())
        assertEquals(listed.getValue("$job"), request(port, "GET", "/api/v1/jobs/$job", *session.headers).json("Job"))
    }

    /** 배포하는 동안 새 버전이 만든 작업 하나 때문에 이전 버전의 목록이 통째로 500 이 되지 않는다. */
    @ParameterizedTest
    @ValueSource(ints = [1, 20])
    fun `jobs of an unknown type are left out`(limit: Int) {
        val runs = List(2) { session.startRun(port, channel) }
        jdbc.sql(
            """
            INSERT INTO jobs (id, channel_id, subject_type, subject_id, subject_version, type, parameter_hash, status, trace_id)
            VALUES (gen_random_uuid(), :channel, 'CHANNEL', :channel, 0, 'FUTURE_RUN', repeat('a', 64), 'READY', 'trace')
            """,
        ).param("channel", channel).update()
        assertEquals(runs.reversed().take(limit).map { "$it" }, list("limit=$limit").ids())
    }

    /** 화면이 진행 스트림의 사건마다 읽으므로 채널에 쌓인 작업을 훑으면 안 된다. */
    @ParameterizedTest
    @CsvSource("contentId, jobs_revision_created_idx", "topicId, jobs_topic_created_idx")
    fun `the jobs of a content or a topic are found by their index`(filter: String, index: String) {
        val run = session.startRun(port, channel)
        val plan = beans.getBean(TransactionTemplate::class.java).execute { transaction ->
            transaction.setRollbackOnly()
            jdbc.sql(
                """
                INSERT INTO jobs (id, channel_id, subject_type, subject_id, subject_version, type, parameter_hash, status, trace_id)
                SELECT done.id, channel_id, subject_type, subject_id, 0, type, encode(sha256(done.id::text::bytea), 'hex'), 'SUCCEEDED', 'trace'
                FROM (SELECT * FROM jobs WHERE id = ?) one, LATERAL (SELECT gen_random_uuid() AS id FROM generate_series(1, 5000)) done
                """,
            ).param(run).update()
            jdbc.sql("ANALYZE jobs").update()
            jdbc.sql("EXPLAIN ${listSql(byContent = filter == "contentId", byTopic = filter == "topicId")}").params(
                mapOf(
                    "channelId" to channel, "types" to "DISCOVERY_RUN", "status" to null, filter to UUID.randomUUID(),
                    "afterCreatedAt" to OffsetDateTime.parse("9999-01-01T00:00:00Z"), "afterId" to UUID(-1, -1), "limit" to 21,
                ),
            ).query { rs, _ -> rs.getString(1) }.list().joinToString("\n")
        }.orEmpty()
        // 다른 테스트가 남긴 작업 수에 따라 Index Scan 이나 Bitmap Index Scan 이 된다
        assertTrue(index in plan, plan)
        assertFalse("Seq Scan on jobs" in plan, plan)
    }

    private fun script(channel: UUID = this.channel) =
        ReviewedScript(beans, Actor(owner.id, owner.loginId, admin = false), channel)

    /** 수락하고 [failure] 로 끝낸다. 예외의 원인에는 숨길 글이 있다. */
    private fun fail(
        job: UUID, generation: Int, failure: RuntimeException = RetryableJobException("TEMPORARY", cause = IllegalStateException("비밀 응답")),
    ) {
        val (jobs, inbox) = beans.getBean(JobStore::class.java) to beans.getBean(InboxStore::class.java)
        val ttl = Duration.ofMinutes(1)
        val acceptance = JobAcceptance(
            jobs, inbox, beans.getBean(ScriptApprovals::class.java), beans.getBean(ProductionPauseStore::class.java), "test-worker", ttl,
        )
        val completion = JobCompletion(jobs, beans.getBean(OutboxStore::class.java), ttl)
        beans.getBean(TransactionTemplate::class.java).executeWithoutResult {
            val command = JobCommand(UUID.randomUUID(), "trace", channel, 0, job, generation, JobType.DISCOVERY_RUN)
            val accepted = acceptance.accept(command) as AcceptResult.Accepted
            completion.fail(accepted.job, failure)
        }
    }

    private fun response(query: String, session: TestSession = this.session, channel: UUID = this.channel) =
        request(port, "GET", "/api/v1/channels/$channel/jobs?$query", *session.headers)

    private fun list(query: String = "", session: TestSession = this.session, channel: UUID = this.channel): JsonNode =
        response(query, session, channel).json("JobPage")

    private fun JsonNode.items() = this["items"].values()

    private fun JsonNode.ids(): List<String> = items().map { it["jobId"].asString() }
}
