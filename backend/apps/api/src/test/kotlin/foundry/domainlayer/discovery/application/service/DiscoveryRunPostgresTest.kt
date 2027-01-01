package foundry.domainlayer.discovery.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.channel.application.port.out.ProductionSettingsStore
import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.content.application.service.ScriptApprovals
import foundry.domainlayer.discovery.adapter.out.feed.FeedParser
import foundry.domainlayer.discovery.application.port.out.DiscoveryRunStore
import foundry.domainlayer.discovery.application.port.out.FeedItem
import foundry.domainlayer.discovery.application.port.out.FeedOutcome
import foundry.domainlayer.discovery.application.port.out.FeedPort
import foundry.domainlayer.discovery.application.port.out.ResearchAcceptance
import foundry.domainlayer.discovery.application.port.out.ResearchRunStore
import foundry.domainlayer.discovery.application.port.out.TopicCandidateStore
import foundry.domainlayer.discovery.application.port.out.TopicSourceStore
import foundry.domainlayer.discovery.domain.model.NewSignal
import foundry.domainlayer.discovery.domain.model.PickOutcome
import foundry.domainlayer.discovery.domain.model.Score
import foundry.domainlayer.discovery.domain.model.SignalKind
import foundry.domainlayer.job.application.port.out.InboxStore
import foundry.domainlayer.job.application.port.out.JobStore
import foundry.domainlayer.job.application.port.out.Lease
import foundry.domainlayer.job.application.port.out.OutboxStore
import foundry.domainlayer.job.application.port.out.ProductionPauseStore
import foundry.domainlayer.job.application.service.JobAcceptance
import foundry.domainlayer.job.application.service.JobCompletion
import foundry.domainlayer.job.application.service.JobRecovery
import foundry.domainlayer.job.domain.model.AcceptResult
import foundry.domainlayer.job.domain.model.AcceptedJob
import foundry.domainlayer.job.domain.model.JobCommand
import foundry.domainlayer.job.domain.model.JobStatus
import foundry.domainlayer.job.domain.model.JobType
import foundry.domainlayer.job.domain.model.ProductionPause
import foundry.domainlayer.job.domain.model.RetryableJobException
import foundry.domainlayer.topic.application.port.out.TopicStore
import foundry.global.hash.stableHash
import foundry.support.Contracts
import foundry.support.FakeConnectionStore
import foundry.support.PostgresApiTest
import foundry.support.TestPostgres
import foundry.support.TestSession
import foundry.support.TestUser
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.concurrently
import foundry.support.count
import foundry.support.defaultSettings
import foundry.support.newChannel
import foundry.support.newContent
import foundry.support.newTopic
import foundry.support.randomKey
import foundry.support.request
import foundry.support.startDiscovery
import foundry.support.whileFailing
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionOperations
import tools.jackson.databind.JsonNode
import java.time.Clock
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit

private const val FIRST = "https://first.example/rss"
private const val SECOND = "https://second.example/atom"
private const val THIRD = "https://third.example/rss"

private val DATE = LocalDate.parse("2026-06-01")
private val SEOUL = ZoneId.of("Asia/Seoul")

/** 예약 접수, 수집, 고르기와 그 조사의 접수. Kafka 없이 접수한 작업을 바로 실행한다. P2-20 ~ P2-25, P2-73 */
@PostgresApiTest
@ExtendWith(OutputCaptureExtension::class)
class DiscoveryRunPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val settings: ProductionSettingsStore,
    private val jobs: JobStore,
    private val inbox: InboxStore,
    private val outbox: OutboxStore,
    private val approvals: ScriptApprovals,
    private val pauses: ProductionPauseStore,
    private val sources: TopicSourceStore,
    private val runs: DiscoveryRunStore,
    private val candidates: TopicCandidateStore,
    private val recorder: CandidateRecorder,
    private val topics: TopicStore,
    private val access: ChannelAccess,
    private val researchRuns: ResearchRunStore,
    private val transactions: TransactionOperations,
) {
    /** 정한 대로 답하고 읽은 주소를 남긴다. 정하지 않은 주소면 실패한다. */
    private class FakeFeeds : FeedPort {
        val answers = ConcurrentHashMap<String, () -> FeedOutcome>()
        val reads = CopyOnWriteArrayList<String>()

        override fun read(url: String): FeedOutcome {
            reads += url
            return answers.getValue(url)()
        }
    }

    private lateinit var owner: TestUser
    private lateinit var session: TestSession
    private lateinit var channel: UUID
    private val feeds = FakeFeeds()
    private val connections = FakeConnectionStore()
    private val completion = JobCompletion(jobs, outbox, Duration.ofSeconds(60))

    @BeforeEach
    fun createChannel() {
        owner = jdbc.addUser(passwords, admin = true)
        session = owner.openSession(port)
        channel = scheduledChannel()
        connect(owner)
    }

    /** 정지는 다른 시험과 나눠 쓴다. */
    @AfterEach
    fun resume() = listOf(ProductionPause.Global, ProductionPause.Channel(channel)).forEach { pauses.change(it, paused = false) }

    /** 이 두 프로세스는 모두 아직 실행이 없다고 읽은 뒤에 접수한다. P2-20 */
    @Test
    fun `two schedulers at the same time accept one job`(output: CapturedOutput) {
        val barrier = CyclicBarrier(2)
        val late = object : DiscoveryRunStore by runs {
            override fun exists(channelId: UUID, date: LocalDate) =
                runs.exists(channelId, date).also { barrier.await(10, TimeUnit.SECONDS) }
        }
        concurrently(2) { schedule(runs = late).startDue() }
        // jobs 의 업무 키도 두 번째를 막지만, 그때는 오류로 끝난다. 늦은 쪽은 실패가 아니다
        assertFalse("접수하지 못했습니다" in output.out)
        assertEquals(1, jdbc.count("discovery_runs WHERE channel_id = ? AND run_date = ?", channel, DATE))
        assertEquals(1, jdbc.count("jobs WHERE channel_id = ? AND input = '{\"scheduledDate\":\"2026-06-01\"}'", channel))
        assertEquals(1, jdbc.count("outbox_events WHERE channel_id = ? AND event_type = 'DISCOVERY_RUN_REQUESTED'", channel))

        schedule().startDue()
        schedule(now = "2026-06-01T12:59").startDue()
        assertEquals(1, jdbc.count("jobs WHERE channel_id = ?", channel))
        schedule(now = "2026-06-02T07:00").startDue()
        assertEquals(2, jdbc.count("jobs WHERE channel_id = ?", channel))
    }

    /** 현재 버전만 본다. 시각을 지우면 예전 버전의 시각으로 돌지 않는다. */
    @Test
    fun `a channel that cleared its time starts nothing`() {
        settings.insert(channel, 3, defaultSettings, owner.id)
        schedule().startDue()
        assertEquals(0, jdbc.count("jobs WHERE channel_id = ?", channel))
    }

    @Test
    fun `a channel that fails does not stop the others and leaves nothing`(output: CapturedOutput) {
        val other = scheduledChannel()
        jdbc.whileFailing("INSERT", "outbox_events", "NEW.channel_id = '$channel'") {
            schedule(channels = setOf(channel, other)).startDue()
        }
        assertEquals(0, jdbc.count("discovery_runs WHERE channel_id = ?", channel))
        assertEquals(1, jdbc.count("jobs WHERE channel_id = ?", other))
        assertFalse("failure for test" in output.out, "예외 메시지는 남기지 않는다")
        schedule(channels = setOf(channel, other)).startDue()
        assertEquals(1 to 1, jdbc.count("jobs WHERE channel_id = ?", channel) to jdbc.count("jobs WHERE channel_id = ?", other))
    }

    /** 피드의 XML 부터 주제까지. 같은 작업을 다시 실행해도 아무것도 바뀌지 않는다. P2-20, P2-21 */
    @Test
    fun `an executed job changes nothing when it runs again`() {
        val rss = """
            <rss version="2.0"><channel>
              <item><title>AI는 왜 물을 많이 쓸까?</title><link>https://first.example/1</link><guid>1</guid></item>
              <item><title>해저 케이블은 어떻게 고칠까</title><guid>2</guid></item>
            </channel></rss>
        """
        val atom = """
            <feed xmlns="http://www.w3.org/2005/Atom"><entry><id>a</id><title>왜 AI는 물을 많이 쓸까요</title>
              <link href="https://second.example/a"/><updated>2026-05-31T00:00:00Z</updated></entry></feed>
        """
        source(FIRST) { FeedParser.parse(rss.toByteArray()) }
        source(SECOND) { FeedParser.parse(atom.toByteArray()) }
        val job = startScheduled()
        handler().run(job, Lease())

        val candidates = rows("topic_candidates")
        val picked = candidates.single { it["status"].asString() == "SELECTED" }
        assertEquals(2, candidates.size)
        assertEquals("AI는 왜 물을 많이 쓸까?", picked["question"].asString(), "출처 두 곳에 나온 질문이 앞선다")
        assertEquals("${job.id}", picked["selected_run_id"].asString())
        val topic = rows("topics").single()
        assertEquals(listOf("AI는 왜 물을 많이 쓸까?", "TRIAGED"), listOf("title", "status").map { topic[it].asString() })
        assertEquals(topic["id"], picked["topic_id"])
        assertEquals("PICKED" to 0, outcome(job))
        assertEquals(0, jdbc.count("approvals WHERE channel_id = ?", channel), "고른 것은 승인이 아니다(ADR-027)")
        assertEquals(0, jdbc.count("audit_log WHERE channel_id = ? AND entity_type = 'TOPIC_CANDIDATE'", channel))

        val before = everything()
        handler().run(job, Lease())
        assertEquals(before, everything())
        assertEquals(listOf(FIRST, SECOND), feeds.reads)
    }

    /** 고르다가 멈춘 작업은 출처를 다시 읽지 않고 고르기만 다시 한다. */
    @Test
    fun `a job that stopped while picking picks once when it runs again`() {
        source(FIRST) { read("하나", "둘") }
        source(SECOND) { FeedOutcome.Failed("FEED_HTTP_ERROR") }
        val job = startScheduled()
        jdbc.whileFailing("UPDATE", "discovery_runs", "NEW.id = '${job.id}'") {
            assertThrows(RuntimeException::class.java) { handler().run(job, Lease()) }
        }
        assertEquals(0, jdbc.count("topics WHERE channel_id = ?", channel))
        assertEquals(0, selected())

        feeds.answers[SECOND] = { read("셋") }
        handler().run(job, Lease())
        assertEquals(listOf(FIRST, SECOND, SECOND), feeds.reads, "실패한 출처만 다시 읽는다")
        assertEquals(1 to 1, selected() to jdbc.count("topics WHERE channel_id = ?", channel))
        assertEquals(listOf(null, null), sourceErrors(job))
    }

    /** P2-20. heartbeat 스레드가 아직 모르는 사이 회수됐다. 그 뒤로는 한 행도 쓰지 않는다. */
    @Test
    fun `an execution that lost its lease writes nothing`() {
        source(FIRST) { read("하나") }
        val job = startScheduled()
        source(SECOND) { read("둘").also { takeOver(job) } }
        source(THIRD) { error("읽지 않는다") }
        val lease = Lease()
        handler().run(job, lease)
        assertFalse(lease.lost)
        assertEquals(listOf("하나"), questions())
        assertEquals(1, jdbc.count("discovery_source_results WHERE job_id = ?", job.id))
        assertEquals(listOf(FIRST, SECOND), feeds.reads)
        assertEquals(null to null, outcome(job))
    }

    /** P2-20. 종료 유예가 지나면 lease 는 남은 채 interrupt 만 걸린다. 끊긴 읽기를 실패로 적으면 모자란 후보로 고른다. */
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `an execution interrupted by shutdown writes nothing`(throws: Boolean) {
        record("이미 있던 후보")
        source(FIRST) {
            if (throws) throw InterruptedException()
            Thread.currentThread().interrupt()
            FeedOutcome.Failed("FEED_READ_FAILED")
        }
        source(SECOND) { error("읽지 않는다") }
        val job = startScheduled()
        handler().run(job, Lease())
        assertTrue(Thread.interrupted(), "실행기가 볼 수 있게 표시를 남긴다")
        assertEquals(listOf(FIRST), feeds.reads)
        assertEquals(emptyList<String?>(), sourceErrors(job))
        assertEquals(null to null, outcome(job))

        feeds.answers[FIRST] = { read("하나") }
        feeds.answers[SECOND] = { read("둘") }
        handler().run(job, Lease())
        assertEquals("PICKED" to 0, outcome(job))
    }

    /** 읽을 출처가 없으면 고르기가 첫 쓰기다. */
    @Test
    fun `an execution that lost its lease picks nothing`() {
        record("하나")
        val job = startScheduled()
        takeOver(job)
        handler().run(job, Lease())
        assertEquals(0 to 0, selected() to jdbc.count("topics WHERE channel_id = ?", channel))
        assertEquals(null to null, outcome(job))
    }

    /** 확인만 하고 놓으면 확인과 커밋 사이에 회수된다. */
    @Test
    fun `the job stays locked until its rows are committed`() {
        source(FIRST) { read("하나") }
        val job = startScheduled()
        val free = mutableListOf<Boolean>()
        fun check() = TestPostgres.connect().use { other ->
            val sql = "SELECT 1 FROM jobs WHERE id = '${job.id}' FOR NO KEY UPDATE SKIP LOCKED"
            other.createStatement().executeQuery(sql).use { free += it.next() }
        }
        val checking = object : DiscoveryRunStore by runs {
            override fun saveRead(channelId: UUID, jobId: UUID, sourceId: UUID, itemCount: Int) =
                runs.saveRead(channelId, jobId, sourceId, itemCount).also { check() }

            override fun finish(runId: UUID, outcome: PickOutcome, waitingCount: Int?) =
                runs.finish(runId, outcome, waitingCount).also { check() }
        }
        handler(runs = checking).run(job, Lease())
        assertEquals(listOf(false, false), free)
    }

    /** P2-23. 오류 코드 밖의 것은 화면과 로그에 남기지 않는다. */
    @Test
    fun `one failing source does not stop the others`(output: CapturedOutput) {
        source(FIRST) { FeedOutcome.Failed("FEED_HTTP_ERROR") }
        source(SECOND) { error("비밀 $SECOND") }
        source(THIRD) { read("셋") }
        val job = startScheduled()
        handler().run(job, Lease())
        assertEquals("PICKED" to 0, outcome(job))

        val run = recentRuns().single()
        assertEquals(
            listOf("${job.id}", "RUNNING", "2026-06-01", "PICKED"),
            listOf("jobId", "status", "runDate", "pickOutcome").map { run[it].asString() },
        )
        assertEquals(
            listOf("\"FEED_HTTP_ERROR\"" to "null", "\"FEED_READ_FAILED\"" to "null", "null" to "1"),
            run["sources"].values().map { "${it["errorCode"]}" to "${it["itemCount"]}" },
        )
        assertTrue("FEED_HTTP_ERROR" in output.out)
        assertFalse("비밀" in output.out || "second.example" in output.out, "예외 메시지와 주소는 남기지 않는다")
    }

    /** P2-22 */
    @Test
    fun `only the registered addresses of the channel are read`() {
        source(FIRST) { read("하나") }
        val archived = source(SECOND) { error("읽지 않는다") }
        sources.archive(archived)
        val other = scheduledChannel()
        source(THIRD, other) { error("읽지 않는다") }
        handler().run(startScheduled(), Lease())
        assertEquals(listOf(FIRST), feeds.reads)
    }

    @Test
    fun `a job started by a person collects and picks nothing`() {
        source(FIRST) { read("하나") }
        assertEquals(202, startDiscovery(port, session, channel).statusCode())
        val job = accept()
        handler().run(job, Lease())
        assertEquals(listOf("하나") to 0, questions() to selected())
        val run = recentRuns().single()
        assertTrue(listOf("runDate", "pickOutcome", "waitingCount").all { run[it].isNull })
    }

    /** 피드에는 어제 본 항목이 그대로 있다. 제목이 바뀐 옛 항목도 새 소재가 아니다. */
    @Test
    fun `items seen before add neither signals nor candidates`() {
        source(FIRST) { FeedOutcome.Read(listOf(FeedItem("1", "하나", null, null), FeedItem("2", "둘", null, null))) }
        handler().run(startScheduled(), Lease())
        feeds.answers[FIRST] = {
            FeedOutcome.Read(listOf(FeedItem("1", "제목이 바뀜", null, null), FeedItem("3", "셋", null, null)))
        }
        handler().run(startScheduled(DATE.plusDays(1)), Lease())
        assertEquals(listOf("둘", "셋", "하나"), questions())
        assertEquals(3, jdbc.count("discovery_signals WHERE channel_id = ?", channel))
    }

    /** 오래된 항목까지 본다면 다시 읽을 때마다 밀려 있던 옛 항목이 들어온다. */
    @Test
    fun `only the thirty newest items are looked at`() {
        source(FIRST) { read(*Array(40) { "질문 $it" }) }
        repeat(2) { handler().run(startScheduled(DATE.plusDays(it.toLong())), Lease()) }
        assertEquals((0 until 30).map { "질문 $it" }.toSet(), questions().toSet())
    }

    /** P2-24. 확인을 기다리는 콘텐츠와, 골랐는데 아직 만들지 않은 소재를 함께 센다. */
    @ParameterizedTest
    @CsvSource("3, 0", "0, 3", "2, 1")
    fun `nothing is picked while three things wait for a person`(contents: Int, chosen: Int) {
        waitFor(contents, chosen)
        record("오늘의 후보")
        val job = startScheduled()
        handler().run(job, Lease())
        assertEquals("WAITING_LIMIT" to 3, outcome(job))
        assertEquals(chosen, selected())
    }

    /** 하루 세 개를 고르는 채널도 두 개가 기다리면 하나만 고른다. 기다리지 않는 것은 세지 않는다. */
    @Test
    fun `the waiting ones take the place of new picks`() {
        waitFor(contents = 1, chosen = 1)
        val started = record("이미 만드는 중")
        choose(started)
        newContent(port, session, topicOf(started))
        val rejected = record("고르고 제외함").also(::choose)
        assertEquals(200, act(rejected, "reject"))
        record("후보 하나", "후보 둘", "후보 셋")

        settings.insert(channel, 3, defaultSettings.copy(discoveryTime = LocalTime.of(7, 0), dailyTopicCount = 3), owner.id)
        val job = startScheduled()
        handler().run(job, Lease())
        assertEquals("PICKED" to 2, outcome(job))
        assertEquals(1, jdbc.count("topic_candidates WHERE selected_run_id = ?", job.id))
    }

    /** P2-24. 보관한 콘텐츠는 기다리지 않는다. 되돌리면 다시 기다린다. 섞여 있으면 보관하지 않은 것만 센다. */
    @ParameterizedTest
    @CsvSource("0, PICKED, 0", "1, PICKED, 1", "2, PICKED, 2", "3, WAITING_LIMIT, 3")
    fun `archived contents do not wait for a person until they are restored`(restored: Int, outcome: String, waiting: Int) {
        val contents = waitFor(contents = 3, chosen = 0)
        contents.forEach { archive(it) }
        contents.take(restored).forEach { archive(it, "DELETE") }
        record("오늘의 후보")
        val job = startScheduled()
        handler().run(job, Lease())
        assertEquals(outcome to waiting, outcome(job))
        assertEquals(if (outcome == "PICKED") 1 else 0, selected())
    }

    /** 고른 소재의 콘텐츠를 보관해도 아직 만들지 않은 소재로 돌아가지 않는다. 남은 콘텐츠가 있으면 그것만 센다. */
    @Test
    fun `a chosen candidate does not wait again when its content is archived`() {
        val (archived, both) = List(2) { index -> record("만든 소재 $index").also(::choose) }.map(::topicOf)
        archive(reviewing(archived))
        archive(reviewing(both))
        reviewing(both)
        record("아직 만들지 않은 소재").also(::choose)
        record("오늘의 후보")
        val job = startScheduled()
        handler().run(job, Lease())
        assertEquals("PICKED" to 2, outcome(job))
        assertEquals(1, jdbc.count("topic_candidates WHERE selected_run_id = ?", job.id))
    }

    @Test
    fun `candidates a person put aside are not picked`() {
        assertEquals(200, act(record("보류"), "hold"))
        assertEquals(200, act(record("제외"), "reject"))
        val job = startScheduled()
        handler().run(job, Lease())
        assertEquals("NO_CANDIDATE" to 0, outcome(job))
    }

    /** P2-24. 밀린 작업이 한꺼번에 돌아도 지난 날의 몫까지 고르지 않는다. */
    @Test
    fun `an older run picks nothing once a later one exists`() {
        record("하나", "둘")
        val (old, new) = listOf(DATE, DATE.plusDays(1)).map(::startScheduled)
        handler().run(old, Lease())
        assertEquals("SUPERSEDED" to null, outcome(old))
        handler().run(new, Lease())
        assertEquals("PICKED" to 0, outcome(new))
        assertEquals(1, selected())
        assertEquals(listOf("PICKED", "SUPERSEDED"), recentRuns().map { it["pickOutcome"].asString() })
    }

    /** 순위를 읽은 뒤 잠그기 전에 사람이 그 후보를 제외했다. */
    @Test
    fun `a candidate a person took away while picking is not picked`() {
        val (first, second) = listOf("하나", "둘").map { record(it) }
        val job = startScheduled()
        val slow = object : TopicCandidateStore by candidates {
            override fun findTopOpen(channelId: UUID, limit: Int) =
                candidates.findTopOpen(channelId, limit).also { assertEquals(200, act(it.single(), "reject")) }
        }
        val failure = assertThrows(RetryableJobException::class.java) { handler(candidates = slow).run(job, Lease()) }
        assertEquals("CANDIDATES_CHANGED", failure.errorCode)
        assertEquals(null to null, outcome(job))

        handler().run(job, Lease())
        assertEquals(listOf("REJECTED", "SELECTED"), listOf(first, second).map(::status))
    }

    /** 이름을 바꾸려면 보관하고 다시 등록한다. 그때마다 관심이 오르면 순위가 틀린다. */
    @Test
    fun `an address registered again counts as one source`() {
        repeat(2) {
            val source = source(FIRST) { read("하나") }
            handler().run(startScheduled(DATE.plusDays(it.toLong())), Lease())
            sources.archive(source)
        }
        assertEquals(2, jdbc.count("discovery_signals WHERE channel_id = ?", channel))
        assertEquals(10, rows("topic_candidates").single()["known_points"].intValue())
    }

    /** P2-25. 피드와 CSV 가 같은 질문을 반대 순서로 가져온다. 들어온 순서대로 잠그면 서로를 기다린다. */
    @Test
    fun `the same questions in opposite order do not deadlock`() {
        val source = source(FIRST) { error("읽지 않는다") }
        val questions = List(4) { "겹치는 질문 $it" }
        val feed = questions.map {
            NewSignal(SignalKind.RSS, it, sourceId = source, itemHash = stableHash(it))
        }
        val csv = questions.reversed().map { NewSignal(SignalKind.CSV, it, createdBy = owner.id) }
        val barrier = CyclicBarrier(2)
        // 첫 후보를 잠근 채 상대를 기다린다. 같은 후보에서 시작했다면 한쪽은 여기 오지 못하므로 1초 뒤에 간다
        val meeting = object : TopicCandidateStore by candidates {
            override fun upsert(id: UUID, channelId: UUID, question: String, questionHash: String, memo: String?, score: Score) =
                candidates.upsert(id, channelId, question, questionHash, memo, score)
                    .also { runCatching { barrier.await(1, TimeUnit.SECONDS) } }
        }
        concurrently(2) { side ->
            transactions.executeWithoutResult { CandidateRecorder(meeting).record(channel, listOf(feed, csv)[side]) }
        }
        assertEquals(questions, questions())
        assertEquals(8, jdbc.count("discovery_signals WHERE channel_id = ?", channel))
        assertEquals(4, jdbc.count("topic_candidates WHERE channel_id = ? AND known_points = 10", channel))
    }

    /** P2-73. 사람이 접수한 조사와 같은 작업이고, 시작한 쪽과 구독의 주인만 다르다. 다시 실행해도 그대로다. */
    @Test
    fun `every picked topic starts one research`(output: CapturedOutput) {
        settings.insert(channel, 3, defaultSettings.copy(discoveryTime = LocalTime.of(7, 0), dailyTopicCount = 2), owner.id)
        // 채널을 만든 사람이 아니라 연결한 사람의 구독을 쓴다. EDITOR 부터 작업을 시작할 수 있다
        val editor = jdbc.addUser(passwords, admin = true).also { jdbc.addMember(channel, it, "EDITOR") }
        connect(editor)
        record("비밀 하나", "비밀 둘", "비밀 셋")
        val job = startScheduled()
        handler(accepting = true).run(job, Lease())
        assertEquals("PICKED" to 0, outcome(job))

        val picked = rows("topics").map { it["id"].asString() }.toSet()
        assertEquals(2, picked.size)
        val started = researchJobs()
        assertEquals(picked, started.map { it["topic_id"].asString() }.toSet())
        assertEquals(2, started.size)
        started.forEach { row ->
            val topic = row["topic_id"].asString()
            val expected = mapOf(
                "subject_type" to "TOPIC", "subject_id" to topic, "subject_version" to "0", "status" to "READY",
                "input" to "{\"requestId\":\"${job.id}\"}", "trace_id" to job.traceId,
            )
            assertEquals(expected, expected.mapValues { (name, _) -> row[name].let { if (it.isString) it.asString() else "$it" } })

            val envelope = rows("outbox_events").single { it["job_id"] == row["id"] }["envelope"]
            assertEquals(emptySet<String>(), Contracts.violations(Contracts.schema("kafka/event-envelope-v1.schema.json"), envelope))
            val names = mapOf(
                "eventType" to "TOPIC_RESEARCH_REQUESTED", "aggregateId" to topic, "topicId" to topic, "subjectVersion" to "0",
                "dispatchGeneration" to "1", "traceId" to job.traceId, "causationId" to "${job.commandEventId}",
            )
            assertEquals(names, names.mapValues { (name, _) -> envelope[name].asString() })

            val run = rows("research_runs").single { it["id"] == row["id"] }
            val first = mapOf(
                "topic_id" to topic, "base_research_revision" to "0", "started_by" to "SCHEDULE", "requested_by" to "${editor.id}",
                "stage" to "COLLECT",
            )
            assertEquals(first, first.mapValues { (name, _) -> run[name].asString() })
        }
        assertEquals(0, jdbc.count("audit_log WHERE channel_id = ? AND action = 'JOB_REQUESTED'", channel), "사람이 접수한 것이 아니다")
        assertFalse("비밀" in output.out || editor.loginId in output.out, "주제의 글과 사람을 남기지 않는다")

        val before = everything() + listOf(researchJobs())
        handler(accepting = true).run(job, Lease())
        assertEquals(before, everything() + listOf(researchJobs()))
    }

    enum class Refusal(val reason: String) {
        NOT_CONNECTED("동의한 ChatGPT 연결이 없습니다"), NOT_AGREED("동의한 ChatGPT 연결이 없습니다"),
        RELOGIN_REQUIRED("동의한 ChatGPT 연결이 없습니다"), OWNER_INACTIVE("동의한 ChatGPT 연결이 없습니다"),
        NOT_MEMBER("이 채널의 작업을 시작할 수 없습니다"), VIEWER("이 채널의 작업을 시작할 수 없습니다"),
    }

    /** P2-73. 수집을 접수한 뒤에 바뀐 것도 본다. 고른 소재는 남아 사람이 조사를 접수할 수 있다. */
    @ParameterizedTest
    @EnumSource
    fun `a pick without a usable subscription starts no research`(refusal: Refusal, output: CapturedOutput) {
        record("비밀 하나")
        val job = startScheduled()
        val connection = checkNotNull(connections.find()).connectionId
        val other = jdbc.addUser(passwords, admin = true)
        when (refusal) {
            Refusal.NOT_CONNECTED -> connections.clear()
            Refusal.NOT_AGREED -> connections.withdrawScheduledUse(connection)
            Refusal.RELOGIN_REQUIRED -> connections.requireRelogin(connection)
            Refusal.OWNER_INACTIVE -> connections.ownerActive = false
            Refusal.NOT_MEMBER -> connect(other)
            Refusal.VIEWER -> connect(other).also { jdbc.addMember(channel, other, "VIEWER") }
        }
        // 시작할 조사가 없으면 정지도 보지 않는다
        pauses.change(ProductionPause.Channel(channel), paused = true)
        handler(accepting = true).run(job, Lease())
        assertEquals("PICKED" to 0, outcome(job))
        assertEquals(1 to 0, selected() to research())
        val told = output.out.lines().filter { "조사를 시작하지 않습니다" in it }
        assertTrue(refusal.reason in told.single() && "$channel" in told.single(), "$told")
        assertFalse("비밀" in output.out || other.loginId in output.out)

        pauses.change(ProductionPause.Channel(channel), paused = false)
        val topic = rows("topics").single()["id"].asString()
        val response = request(
            port, "POST", "/api/v1/topics/$topic/research-jobs", *session.headers, "Idempotency-Key", randomKey(),
            body = "{\"subjectVersion\":0}",
        )
        assertEquals(202, response.statusCode(), response.body())
        assertEquals("USER", rows("research_runs").single()["started_by"].asString())
    }

    /** P2-73. 받을 worker 를 준비하지 않은 환경. 지금까지처럼 정지한 사이에도 고르기만 한다. */
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `nothing is researched unless the environment accepts research`(paused: Boolean, output: CapturedOutput) {
        record("하나")
        val job = startScheduled()
        pauses.change(ProductionPause.Channel(channel), paused)
        handler(accepting = false).run(job, Lease())
        assertEquals("PICKED" to 0, outcome(job))
        assertEquals(1 to 0, selected() to research())
        assertEquals(1, jdbc.count("outbox_events WHERE channel_id = ?", channel), "수집의 명령뿐이다")
        assertFalse("고른 소재의 조사" in output.out)
    }

    /** P2-73. 고르기와 조사는 함께 남거나 함께 없다. */
    @ParameterizedTest
    @CsvSource(
        "UPDATE, discovery_runs, NEW.pick_outcome = 'PICKED'",
        "INSERT, jobs, NEW.type = 'TOPIC_RESEARCH'",
        "INSERT, outbox_events, NEW.event_type = 'TOPIC_RESEARCH_REQUESTED'",
        "INSERT, research_runs, true",
        quoteCharacter = '"',
    )
    fun `a pick that fails leaves no research and starts one when it runs again`(event: String, table: String, condition: String) {
        record("하나")
        val job = startScheduled()
        jdbc.whileFailing(event, table, "NEW.channel_id = '$channel' AND $condition") {
            assertThrows(RuntimeException::class.java) { handler(accepting = true).run(job, Lease()) }
        }
        assertNothingPicked(job)
        handler(accepting = true).run(job, Lease())
        assertEquals("PICKED" to 0, outcome(job))
        assertEquals(1 to 1, selected() to research())
    }

    /** P2-73 */
    @Test
    fun `an execution that lost its lease starts no research`() {
        record("하나")
        val job = startScheduled()
        takeOver(job)
        handler(accepting = true).run(job, Lease())
        assertNothingPicked(job)
    }

    /**
     * P2-73. 조사 없이 고르기만 남으면 그날의 조사를 사람이 눌러야 한다. 실패한 시도 하나만 쓰고 재개까지 기다리며, 재개하면 읽은
     * 출처는 두고 고르기부터 한다.
     */
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a pause while collecting delays the pick until it is resumed`(global: Boolean) {
        val scope = if (global) ProductionPause.Global else ProductionPause.Channel(channel)
        source(FIRST) { read("하나").also { pauses.change(scope, paused = true) } }
        val job = startScheduled()
        val failure = assertThrows(RetryableJobException::class.java) { handler(accepting = true).run(job, Lease()) }
        assertEquals("PRODUCTION_PAUSED", failure.errorCode)
        assertNothingPicked(job)
        assertEquals(listOf("하나"), questions())

        assertEquals(JobStatus.RETRY_WAIT, transactions.execute { completion.fail(job, failure) })
        jdbc.sql("UPDATE jobs SET next_run_at = clock_timestamp() WHERE id = ?").param(job.id).update()
        assertFalse(job.id in releaseDue(), "정지한 동안에는 시도를 쓰지 않는다")
        pauses.change(scope, paused = false)
        assertTrue(job.id in releaseDue())

        val again = accept()
        assertEquals(2 to 2, again.attempt to again.generation)
        handler(accepting = true).run(again, Lease())
        assertEquals("PICKED" to 0, outcome(job))
        assertEquals(1 to 1, selected() to research())
        assertEquals(listOf(FIRST), feeds.reads)
    }

    /**
     * P2-73. 정지한 동안에는 다음 예약의 실행 행이 없다. 재개한 직후 밀린 작업이 먼저 돌아도 다음 예약이 됐으면 물러나고, 아직이거나
     * 6시간이 지나 건너뛰었으면 밀린 작업이 고른다.
     */
    @ParameterizedTest
    @CsvSource(
        "2026-06-01T23:00, PICKED", "2026-06-02T06:59, PICKED", "2026-06-02T07:00, SUPERSEDED", "2026-06-02T13:00, SUPERSEDED",
        "2026-06-02T13:01, PICKED",
    )
    fun `a delayed run steps aside once the next one is due`(now: String, expected: String) {
        record("하나", "둘")
        val job = startScheduled()
        handler(accepting = true, now = now).run(job, Lease())
        assertEquals(expected, outcome(job).first)
        val picked = if (expected == "PICKED") 1 else 0
        assertEquals(picked to picked, selected() to research())
    }

    /** P2-73. 예약을 끈 뒤에는 남은 작업도 고르거나 조사하지 않는다. */
    @Test
    fun `a run picks nothing once the schedule is cleared`() {
        record("하나")
        val job = startScheduled()
        settings.insert(channel, 3, defaultSettings, owner.id)
        handler(accepting = true).run(job, Lease())
        assertEquals("SUPERSEDED" to null, outcome(job))
        assertEquals(0 to 0, selected() to research())
    }

    /** P2-73. 고를 것이 없으면 시작할 조사도 없어 정지를 기다리지 않는다. */
    @Test
    fun `a pause does not delay a run that picks nothing`() {
        val job = startScheduled()
        pauses.change(ProductionPause.Channel(channel), paused = true)
        handler(accepting = true).run(job, Lease())
        assertEquals("NO_CANDIDATE" to 0, outcome(job))
    }

    /** P2-73. 사람이 시작한 일에는 사람이 다음을 정한다. */
    @Test
    fun `what a person collects or chooses starts no research`() {
        source(FIRST) { read("하나") }
        assertEquals(202, startDiscovery(port, session, channel).statusCode())
        handler(accepting = true).run(accept(), Lease())
        choose(record("둘"))
        assertEquals(listOf("하나", "둘").sorted() to 1, questions() to selected())
        assertEquals(0, research())
    }

    private fun scheduledChannel(): UUID = newChannel(port, session).also {
        settings.insert(it, 2, defaultSettings.copy(discoveryTime = LocalTime.of(7, 0)), owner.id)
    }

    /** 다른 시험의 채널을 건드리지 않게 [channels] 만 본다. */
    private fun schedule(
        now: String = "${DATE}T07:00", channels: Set<UUID> = setOf(channel), runs: DiscoveryRunStore = this.runs,
    ): DiscoverySchedule {
        val mine = object : ProductionSettingsStore by settings {
            override fun findWithDiscoveryTime() = settings.findWithDiscoveryTime().filter { it.channelId in channels }
        }
        return DiscoverySchedule(mine, connections, runs, jobs, outbox, transactions, clockAt(now))
    }

    private fun clockAt(now: String) = Clock.fixed(LocalDateTime.parse(now).atZone(SEOUL).toInstant(), SEOUL)

    /** [user] 가 연결하고 예약 작업에도 동의했다. */
    private fun connect(user: TestUser) {
        val connection = UUID.randomUUID()
        connections.connect(connection, user.id)
        connections.consentToScheduledUse(connection)
    }

    /** [accepting] 이면 이 환경이 조사를 접수한다. */
    private fun handler(
        candidates: TopicCandidateStore = this.candidates, runs: DiscoveryRunStore = this.runs, accepting: Boolean = false,
        now: String = "${DATE}T07:00",
    ): DiscoveryHandler {
        val started = ScheduledResearch(ResearchAcceptance { accepting }, connections, access, jobs, outbox, researchRuns)
        return DiscoveryHandler(sources, runs, candidates, recorder, topics, settings, started, feeds, completion, transactions, clockAt(now))
    }

    /** [date] 의 예약을 접수하고 worker 처럼 수락한다. */
    private fun startScheduled(date: LocalDate = DATE): AcceptedJob {
        schedule(now = "${date}T07:00").startDue()
        return accept()
    }

    /** 채널의 하나뿐인 READY 수집을 수락한다. */
    private fun accept(): AcceptedJob {
        val command = jdbc
            .sql(
                """
                SELECT o.event_id, o.job_id, o.dispatch_generation
                FROM outbox_events o JOIN jobs j ON (j.id, j.dispatch_generation) = (o.job_id, o.dispatch_generation)
                WHERE j.channel_id = ? AND j.status = 'READY' AND j.type = 'DISCOVERY_RUN'
                """,
            )
            .param(channel)
            .query { rs, _ ->
                JobCommand(
                    rs.getObject("event_id", UUID::class.java), "trace", channel, subjectVersion = 0,
                    rs.getObject("job_id", UUID::class.java), rs.getInt("dispatch_generation"), JobType.DISCOVERY_RUN,
                )
            }.single()
        val acceptance = JobAcceptance(jobs, inbox, approvals, pauses, "test", Duration.ofSeconds(60))
        return (transactions.execute { acceptance.accept(command) } as AcceptResult.Accepted).job
    }

    /** 때가 된 작업에 새 명령을 낸다. 다른 시험이 남긴 작업까지 있어 더 없을 때까지 한다. */
    private fun releaseDue(): List<UUID> {
        val recovery = JobRecovery(jobs, outbox, Duration.ofMinutes(5))
        return generateSequence { transactions.execute { recovery.releaseDueRetries() }.ifEmpty { null } }.flatten().map { it.id }.toList()
    }

    /** 회수한 작업을 다른 worker 가 가져갔다. */
    private fun takeOver(job: AcceptedJob) =
        assertEquals(1, jdbc.sql("UPDATE jobs SET lease_token = ? WHERE id = ?").params(UUID.randomUUID(), job.id).update())

    private fun source(url: String, channel: UUID = this.channel, answer: () -> FeedOutcome): UUID {
        feeds.answers[url] = answer
        val id = UUID.randomUUID()
        sources.insert(id, channel, "출처", url, owner.id)
        return id
    }

    private fun read(vararg titles: String): FeedOutcome =
        FeedOutcome.Read(titles.map { FeedItem(id = it, title = it, link = null, publishedAt = null) })

    /** CSV 로 들어온 후보. 마지막 것의 ID. */
    private fun record(vararg questions: String): UUID = questions.map { question ->
        checkNotNull(
            transactions.execute {
                recorder.record(channel, listOf(NewSignal(SignalKind.CSV, question, createdBy = owner.id))).single().candidateId
            },
        )
    }.last()

    /** 기다리는 콘텐츠의 ID. */
    private fun waitFor(contents: Int, chosen: Int): List<UUID> {
        repeat(chosen) { choose(record("고른 소재 $it")) }
        return listOf("AWAITING_SCRIPT_REVIEW", "REVIEW_REQUIRED", "PUBLISH_APPROVAL_REQUIRED").take(contents)
            .map { reviewing(newTopic(port, session, channel), it) }
    }

    private fun reviewing(topic: UUID, state: String = "AWAITING_SCRIPT_REVIEW"): UUID = newContent(port, session, topic).also {
        jdbc.sql("UPDATE contents SET state = ? WHERE id = ?").params(state, it).update()
    }

    /** `DELETE` 는 보관을 되돌린다. */
    private fun archive(content: UUID, method: String = "PUT") = assertEquals(
        204,
        request(port, method, "/api/v1/contents/$content/archive", *session.headers, "Idempotency-Key", randomKey()).statusCode(),
    )

    private fun topicOf(candidate: UUID): UUID =
        jdbc.sql("SELECT topic_id FROM topic_candidates WHERE id = ?").param(candidate).query(UUID::class.java).single()

    private fun choose(candidate: UUID) = assertEquals(200, act(candidate, "select"))

    private fun act(candidate: UUID, action: String): Int = request(
        port, "POST", "/api/v1/topic-candidates/$candidate/$action", *session.headers, "Idempotency-Key", randomKey(),
    ).statusCode()

    private fun recentRuns(): List<JsonNode> {
        val response = request(port, "GET", "/api/v1/channels/$channel/discovery-runs", *session.headers)
        val body = Contracts.json.readTree(response.body())
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema("DiscoveryRunList"), body))
        return body["items"].values().toList()
    }

    private fun rows(table: String): List<JsonNode> =
        jdbc.sql("SELECT to_jsonb(t)::text FROM $table t WHERE channel_id = ? ORDER BY 1").param(channel)
            .query(String::class.java).list().map(Contracts.json::readTree)

    private fun everything() =
        listOf(
            "topic_candidates", "discovery_signals", "discovery_runs", "discovery_source_results", "topics", "outbox_events",
            "research_runs",
        ).map(::rows)

    private fun researchJobs(): List<JsonNode> = rows("jobs").filter { it["type"].asString() == "TOPIC_RESEARCH" }

    /** 채널의 조사. 작업마다 명령과 실행이 하나씩 있다. */
    private fun research(): Int = researchJobs().size.also {
        assertEquals(it, jdbc.count("research_runs WHERE channel_id = ?", channel))
        assertEquals(it, jdbc.count("outbox_events WHERE channel_id = ? AND event_type = 'TOPIC_RESEARCH_REQUESTED'", channel))
    }

    private fun assertNothingPicked(job: AcceptedJob) {
        assertEquals(null to null, outcome(job))
        assertEquals(listOf(0, 0, 0), listOf(selected(), jdbc.count("topics WHERE channel_id = ?", channel), research()))
    }

    private fun questions(): List<String> = rows("topic_candidates").map { it["question"].asString() }.sorted()

    private fun selected() = jdbc.count("topic_candidates WHERE channel_id = ? AND status = 'SELECTED'", channel)

    /** 고른 결과와 그때 기다리던 수. */
    private fun outcome(job: AcceptedJob): Pair<String?, Int?> =
        jdbc.sql("SELECT pick_outcome, waiting_count FROM discovery_runs WHERE id = ?").param(job.id)
            .query { rs, _ -> rs.getString(1) to rs.getObject(2) as Int? }.single()

    private fun sourceErrors(job: AcceptedJob): List<String?> =
        jdbc.sql("SELECT error_code FROM discovery_source_results WHERE job_id = ?").param(job.id)
            .query { rs, _ -> rs.getString(1) }.list()

    private fun status(candidate: UUID): String =
        jdbc.sql("SELECT status FROM topic_candidates WHERE id = ?").param(candidate).query(String::class.java).single()
}
