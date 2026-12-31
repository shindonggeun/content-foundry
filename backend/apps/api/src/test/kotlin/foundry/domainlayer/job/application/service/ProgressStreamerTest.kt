package foundry.domainlayer.job.application.service

import foundry.domainlayer.auth.application.port.out.ClientInfo
import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.application.service.AttemptThrottle
import foundry.domainlayer.auth.application.service.AuthService
import foundry.domainlayer.auth.application.service.RecentMfa
import foundry.domainlayer.auth.domain.model.AuthSettings
import foundry.domainlayer.content.domain.model.ContentState
import foundry.domainlayer.job.adapter.`in`.web.ProgressEvents
import foundry.domainlayer.job.application.port.out.ContentProgressStore
import foundry.domainlayer.job.domain.model.ContentProgress
import foundry.domainlayer.job.domain.model.JobProgress
import foundry.domainlayer.job.domain.model.JobStatus
import foundry.global.error.ResourceNotFoundException
import foundry.global.role.StreamShutdown
import foundry.support.Contracts
import foundry.support.FakeAuditStore
import foundry.support.FakeAuthStore
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.transaction.support.TransactionOperations
import tools.jackson.databind.json.JsonMapper
import java.io.IOException
import java.time.Duration
import java.util.UUID
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/** 진행 스트림이 보내는 글과 끝나는 길. 시계는 기다릴 때마다 테스트가 돌린다. DB 와 이은 것은 ContentEventsPostgresTest 에 있다. */
@ExtendWith(OutputCaptureExtension::class)
class ProgressStreamerTest {
    private val time = TestTimeSource()
    private val users = FakeAuthStore()
    private val auth = AuthService(
        users, users, PlainPasswords, AttemptThrottle(users), FakeAuditStore(), TransactionOperations.withoutTransaction(),
        AuthSettings(Duration.ofHours(12), mfaRequired = false, "Content Foundry"), RecentMfa(users),
    )
    private val session = users.addUser(PlainPasswords).let { auth.login(it.loginId, it.password, ClientInfo("192.0.2.1", null)).session }

    /** 읽을 때마다 답하는 진행. 던지면 DB 장애고 null 이면 멤버가 아니다. */
    private var progress: () -> ContentProgress? = { DRAFT }

    /** 기다릴 때마다 부른다. 인자는 스트림을 연 뒤 지난 초다. */
    private var onTick: (Long) -> Unit = {}
    private val startedAt = time.markNow()
    private val streamer = ProgressStreamer(ContentProgressStore { _, _ -> progress() }, auth, time) {
        time += it
        onTick(elapsed)
    }
    private val elapsed get() = startedAt.elapsedNow().inWholeSeconds

    @Test
    fun `the stream starts with the retry and the whole progress`() {
        val jobs = listOf(JobStatus.READY, JobStatus.READY, JobStatus.BLOCKED).map { JobProgress(UUID.randomUUID(), it, 1, true) }
        val old = JobProgress(UUID.randomUUID(), JobStatus.BLOCKED, 1, onCurrentRevision = false)
        val current = DRAFT.copy(version = 3, state = ContentState.ASSETS_PENDING, revisionNo = 2, jobs = jobs + old)
        progress = { current }
        stopAfter(1)
        val lines = run().lines()
        assertEquals(listOf("retry: 3000", "", "event: snapshot", "id: ${current.id}"), lines.take(4))
        assertEquals(listOf("", ""), lines.drop(5))
        val data = Contracts.json.readTree(lines[4].removePrefix("data: "))
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema("ContentSnapshotEvent"), data))
        val expected = """{"contentId":"$CONTENT","version":3,"state":"ASSETS_PENDING","revisionNo":2,"jobs":{"READY":2,"BLOCKED":1}}"""
        assertEquals(Contracts.json.readTree(expected), data)
    }

    /** 화면이 알아야 할 것만 값을 바꾼다. 읽은 순서는 상관없다. */
    @Test
    fun `the id follows the version and every job of the revision`() {
        val (a, b) = List(2) { JobProgress(UUID.randomUUID(), JobStatus.READY, 1, true) }
        fun id(vararg jobs: JobProgress) = DRAFT.copy(jobs = jobs.toList()).id
        assertTrue(id(a, b).matches(Regex("1-[0-9a-f]{16}")), id(a, b))
        assertEquals(id(a, b), id(b, a))
        val changed = listOf(
            id(), id(a), id(b), id(a, b),
            id(a, JobProgress(b.jobId, JobStatus.RUNNING, 1, true)), id(a, JobProgress(b.jobId, JobStatus.READY, 2, true)),
            DRAFT.copy(version = 2, jobs = listOf(a, b)).id,
        )
        assertEquals(changed.size, changed.toSet().size)
    }

    @Test
    fun `only a change is sent and it is the latest`() {
        progress = { DRAFT.copy(version = 1 + (elapsed / 4).toInt()) }
        stopAfter(9)
        assertEquals(listOf("1", "2", "3"), run().snapshots())
    }

    /** 10초 동안 보낸 것이 없을 때만 보낸다. */
    @Test
    fun `silence is filled every ten seconds and the stream ends after ten minutes`() {
        progress = { DRAFT.copy(version = if (elapsed < 15) 1 else 2) }
        val beats = mutableListOf<Long>()
        val body = run { beats += elapsed }
        assertEquals(listOf("1", "2"), body.snapshots())
        assertEquals(listOf<Long>(10, 25, 35, 45), beats.take(4))
        assertEquals(595, beats.last())
        assertEquals(10.minutes, startedAt.elapsedNow())
    }

    @Test
    fun `the id the browser already has is not sent again`() {
        stopAfter(5)
        assertEquals("retry: 3000\n\n", run(lastEventId = DRAFT.id))
        streamer.stopping = false
        progress = { DRAFT.copy(version = if (elapsed < 8) 1 else 2) }
        stopAfter(9)
        assertEquals(listOf("2"), run(lastEventId = DRAFT.id).snapshots())
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "1", "1-0000000000000000", "0-", "999999999999-ffffffffffffffff", "없는 값"])
    fun `any other id gets the current progress`(lastEventId: String) {
        stopAfter(1)
        assertEquals(listOf("1"), run(lastEventId).snapshots())
    }

    /** 권한을 확인하지 못한 동안 아는 것을 보내지 않는다. */
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `an unreachable database sends no data and closes after twenty seconds`(session: Boolean, output: CapturedOutput) {
        onTick = { seconds ->
            if (seconds == 5L) {
                if (session) users.unavailable = true else progress = { throw DataAccessResourceFailureException("비밀 주소") }
            }
        }
        val body = run()
        assertEquals(listOf("1"), body.snapshots())
        assertEquals(2, body.split(":\n\n").size - 1, "heartbeat 는 이어진다")
        assertEquals(24, elapsed)
        assertTrue("진행을 읽지 못해 스트림을 닫습니다" in output.all)
        assertFalse("비밀" in output.all, output.all)
    }

    @Test
    fun `a database that comes back in time keeps the stream`() {
        progress = {
            if (elapsed in 5..23) throw DataAccessResourceFailureException("테스트 장애")
            DRAFT.copy(version = if (elapsed < 5) 1 else 2)
        }
        stopAfter(40)
        assertEquals(listOf("1", "2"), run().snapshots())
        assertEquals(40, elapsed)
    }

    /** 끝난 세션은 그 뒤의 변경을 받지 못한다. */
    @Test
    fun `a session that ended closes the stream without a word`() {
        progress = { DRAFT.copy(version = if (elapsed < 3) 1 else 2) }
        onTick = { if (it == 3L) auth.logout(session) }
        assertEquals(listOf("1"), run().snapshots())
        assertEquals(3, elapsed)
    }

    @Test
    fun `a membership lost while streaming ends it`() {
        progress = { DRAFT.takeIf { elapsed < 3 } }
        assertEquals(listOf("1"), run().snapshots())
        assertEquals(3, elapsed)
    }

    @Test
    fun `nothing is written before a missing content is refused`() {
        progress = { null }
        val response = MockHttpServletResponse()
        assertThrows(ResourceNotFoundException::class.java) {
            streamer.stream(session, CONTENT, knownId = null, ProgressEvents(response, JSON))
        }
        assertFalse(response.isCommitted)
        assertEquals("", response.contentAsString)
    }

    /** 자리를 돌려주지 않으면 50번째 뒤로는 모두 넘친 것으로 답한다. */
    @Test
    fun `a stream whose client is gone gives its place back`() {
        val gone = object : ProgressClient {
            override fun open(retry: kotlin.time.Duration) = assertEquals(3.seconds, retry)

            override fun snapshot(progress: ContentProgress) = throw IOException("broken pipe")

            override fun heartbeat() = error("보내지 않는다")
        }
        repeat(60) { streamer.stream(session, CONTENT, knownId = null, gone) }
        assertEquals(0, elapsed)
    }

    /** 스트림을 연 채 다음 것을 열어 자리를 채운다. */
    @Test
    fun `the stream past the limit gets the progress once and comes back later`() {
        val bodies = mutableListOf<String>()
        var open = 0
        onTick = { if (++open <= 50) bodies += run(lastEventId = DRAFT.id) else streamer.stopping = true }
        bodies += run()
        // 가장 안쪽이 넘친 것이다. 같은 id 를 갖고 와도 보낸다
        val full = bodies.first()
        assertEquals("retry: 10000", full.lines().first())
        assertEquals(listOf("1"), full.snapshots())
        assertEquals(50, bodies.count { it.startsWith("retry: 3000\n") })

        streamer.stopping = false
        onTick = { streamer.stopping = true }
        assertEquals("retry: 3000", run().lines().first())
    }

    @Test
    fun `a stopping server ends the stream and a started one opens it again`() {
        val shutdown = StreamShutdown(listOf(streamer))
        shutdown.start()
        onTick = { if (it == 2L) shutdown.stop() }
        run()
        assertEquals(2, elapsed)
        shutdown.start()
        assertFalse(streamer.stopping)
    }

    private fun stopAfter(seconds: Long) {
        onTick = { if (it >= seconds) streamer.stopping = true }
    }

    /** 스트림이 끝날 때까지 보낸 글. */
    private fun run(lastEventId: String? = null, onHeartbeat: () -> Unit = {}): String {
        val response = MockHttpServletResponse()
        val events = ProgressEvents(response, JSON)
        val client = object : ProgressClient by events {
            override fun heartbeat() = events.heartbeat().also { onHeartbeat() }
        }
        streamer.stream(session, CONTENT, lastEventId, client)
        return response.contentAsString
    }

    /** 보낸 snapshot 의 버전. */
    private fun String.snapshots(): List<String> =
        lines().filter { it.startsWith("id: ") }.map { it.removePrefix("id: ").substringBefore('-') }

    private object PlainPasswords : PasswordHasher {
        override fun hash(password: String) = password

        override fun matches(password: String, hash: String) = password == hash
    }

    private companion object {
        val JSON: JsonMapper = JsonMapper.builder().build()
        val CONTENT: UUID = UUID.randomUUID()
        val DRAFT = ContentProgress(CONTENT, version = 1, ContentState.DRAFT, revisionNo = null)
    }
}
