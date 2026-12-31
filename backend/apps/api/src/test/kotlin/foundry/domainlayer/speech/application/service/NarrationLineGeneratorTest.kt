package foundry.domainlayer.speech.application.service

import foundry.domainlayer.asset.application.port.out.AssetReference
import foundry.domainlayer.asset.application.port.out.AssetReferenceKind
import foundry.domainlayer.asset.application.port.out.AssetStore
import foundry.domainlayer.asset.application.service.AssetRetentionCheck
import foundry.domainlayer.asset.application.service.GeneratedAssets
import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.budget.application.port.out.BudgetStore
import foundry.domainlayer.budget.application.service.BudgetLedger
import foundry.domainlayer.budget.application.service.ProviderCalls
import foundry.domainlayer.budget.domain.model.RequestState
import foundry.domainlayer.channel.application.port.out.ProductionSettingsStore
import foundry.domainlayer.content.application.service.ScriptApprovals
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.ClaimEntry
import foundry.domainlayer.content.domain.model.ClaimPlace
import foundry.domainlayer.content.domain.model.ClaimTarget
import foundry.domainlayer.content.domain.model.RevisionDraft
import foundry.domainlayer.content.domain.model.RevisionSummary
import foundry.domainlayer.content.domain.model.SceneDraft
import foundry.domainlayer.content.domain.model.scriptSubjectHash
import foundry.domainlayer.job.application.port.out.JobStore
import foundry.domainlayer.job.application.port.out.Lease
import foundry.domainlayer.job.application.port.out.OutboxStore
import foundry.domainlayer.job.application.port.out.ProductionPauseStore
import foundry.domainlayer.job.application.port.out.ProviderSubmissionGate
import foundry.domainlayer.job.application.service.ExecutionSlots
import foundry.domainlayer.job.application.service.JobCompletion
import foundry.domainlayer.job.application.service.JobRunner
import foundry.domainlayer.job.domain.model.AcceptedJob
import foundry.domainlayer.job.domain.model.JobStatus
import foundry.domainlayer.job.domain.model.JobType
import foundry.domainlayer.job.domain.model.ProductionPause
import foundry.domainlayer.notification.application.service.NotificationRequests
import foundry.domainlayer.provider.adapter.out.fake.FakeProvider
import foundry.domainlayer.provider.adapter.out.fake.FakeProvider.Scenario
import foundry.domainlayer.provider.application.port.out.ProviderPort
import foundry.domainlayer.provider.domain.model.Artifact
import foundry.domainlayer.provider.domain.model.Capability
import foundry.domainlayer.provider.domain.model.PreparedRequest
import foundry.domainlayer.provider.domain.model.ProviderRequest
import foundry.domainlayer.provider.domain.model.ProviderRequestRef
import foundry.domainlayer.provider.domain.model.ProviderResult
import foundry.domainlayer.provider.domain.model.ProviderStatus
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.provider.domain.model.SpeechInput
import foundry.domainlayer.provider.domain.model.Submission
import foundry.domainlayer.provider.domain.model.UsageOutcome
import foundry.domainlayer.provider.domain.model.UsageUnit
import foundry.domainlayer.speech.adapter.out.googlechirp.FakeSpeechServer
import foundry.domainlayer.speech.adapter.out.googlechirp.GoogleChirpProvider
import foundry.domainlayer.speech.application.port.out.NarrationLineStore
import foundry.domainlayer.speech.application.port.out.NarrationTrackStore
import foundry.domainlayer.speech.domain.model.NarrationLine
import foundry.domainlayer.speech.domain.model.NarrationRecording
import foundry.domainlayer.speech.domain.model.NarrationTrack
import foundry.domainlayer.speech.domain.model.PronunciationDictionary
import foundry.domainlayer.speech.domain.model.SpeechVoice
import foundry.domainlayer.speech.domain.model.narrationAssetId
import foundry.domainlayer.storage.application.port.out.ObjectStorage
import foundry.domainlayer.storage.domain.model.ByteRange
import foundry.domainlayer.storage.domain.model.FinalKey
import foundry.domainlayer.storage.domain.model.ObjectKey
import foundry.domainlayer.storage.domain.model.StorageUnavailableException
import foundry.global.hash.sha256Hex
import foundry.support.BUDGET_NOW
import foundry.support.RecordingHandler
import foundry.support.ReviewedScript
import foundry.support.StorageApiTest
import foundry.support.TestAccount
import foundry.support.TestMinio
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.approvedSettings
import foundry.support.count
import foundry.support.eventually
import foundry.support.insertDecision
import foundry.support.poolUsage
import foundry.support.randomSlug
import foundry.support.whileFailing
import foundry.support.withScene
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionCallback
import org.springframework.transaction.support.TransactionOperations
import org.springframework.transaction.support.TransactionTemplate
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Clock
import java.time.Duration
import java.time.ZoneOffset
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** 한 줄을 어디에서 멈춰도 스스로는 한 번만 사고, 행은 하나만 남긴다. worker 가 부르는 길은 NarrationLineKafkaTest 가 본다. */
@StorageApiTest
@ExtendWith(OutputCaptureExtension::class)
class NarrationLineGeneratorTest @Autowired constructor(
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val beans: BeanFactory,
    private val transactions: TransactionTemplate,
    private val settings: ProductionSettingsStore,
    private val plans: NarrationPlanService,
    private val dictionaries: PronunciationDictionaryService,
    private val approvals: ScriptApprovals,
    private val tracks: NarrationTrackStore,
    private val lines: NarrationLineStore,
    private val assets: AssetStore,
    private val retention: AssetRetentionCheck,
    private val storage: ObjectStorage,
    private val ledger: BudgetLedger,
    private val budgets: BudgetStore,
    private val notifications: NotificationRequests,
    private val gate: ProviderSubmissionGate,
    private val pauses: ProductionPauseStore,
    private val jobs: JobStore,
    outbox: OutboxStore,
) {
    private val completion = JobCompletion(jobs, outbox, Duration.ofSeconds(60))
    private val channel = UUID.randomUUID()
    private val draft = RevisionDraft(
        "제목",
        listOf(
            SceneDraft(5000, narration = "첫 줄입니다\n둘째 줄입니다", caption = "첫 줄\n둘째 줄"),
            SceneDraft(5000, narration = "끝입니다", caption = "끝"),
        ),
    )
    private lateinit var actor: Actor
    private lateinit var script: ReviewedScript
    private lateinit var account: TestAccount
    private lateinit var pool: UUID

    @BeforeEach
    fun createChannel() {
        val owner = jdbc.addUser(passwords)
        actor = Actor(owner.id, owner.loginId, admin = false)
        jdbc.sql("INSERT INTO channels (id, slug, locale, zone_id) VALUES (?, ?, 'ko-KR', 'Asia/Seoul')")
            .params(channel, randomSlug()).update()
        jdbc.addMember(channel, owner, "OWNER")
        useVoice("fake-ko")
        script = ReviewedScript(beans, actor, channel)
        account = TestAccount(jdbc, model = "fake")
        pool = account.openPool("1000")
    }

    private fun TestAccount.openPool(limit: String): UUID {
        price(UsageUnit.CHARACTERS, capability = Capability.SPEECH)
        return pool(limit, unit = UsageUnit.CHARACTERS)
    }

    @Test
    fun `a line is bought, stored and never bought again`() {
        val plan = approve()
        val provider = Counting()
        val work = Work(plan)
        assertEquals("SUCCEEDED", work.run(generator(provider)))
        val saved = assertOneLine(plan)
        assertEquals(listOf("MOCK", "NOT_PUBLISHABLE"), listOf("source_mode", "rights_status").map(saved::get))
        assertEquals("0/${plan.text(1).length}", jdbc.poolUsage(pool))
        // 지금 쓰는 트랙이 없어도 다음 대본이 다시 쓰는 파일이라 사용처로 센다
        val recording = checkNotNull(lines.find(channel, plan.track.lines.first().lineKey))
        assertEquals(
            setOf(AssetReference(AssetReferenceKind.NARRATION_LINE, recording.id)),
            retention.inspect(actor, channel, recording.assetId).references,
        )

        // 같은 줄을 읽는 다른 작업. 공급사도 예산도 쓰지 않는다
        assertEquals("SUCCEEDED", Work(plan).run(generator(Counting(Scenario.REJECT))))
        assertOneLine(plan)
        assertEquals(listOf(plan.text(1)) to 1, provider.sent.map { it.spokenText } to account.states().size)
    }

    enum class Stop { BEFORE_SUBMIT, RESPONSE_LOST, BEFORE_FILE, BEFORE_COMMIT, AFTER_COMMIT }

    private class WorkerDied : Error()

    /** P3-19. 끝을 적지 못하고 죽은 작업은 사람만 다시 낸다. 요청을 기억하는 공급사라면 그때도 다시 사지 않는다. */
    @ParameterizedTest
    @EnumSource(Stop::class)
    fun `a worker that died anywhere leaves one submission and one line`(stop: Stop) {
        val plan = approve()
        val provider = Counting(if (stop == Stop.RESPONSE_LOST) Scenario.LOSE_RESPONSE else Scenario.SUCCEED)
        val work = Work(plan)
        work.die(
            when (stop) {
                Stop.BEFORE_SUBMIT -> generator(provider, onOpen { throw WorkerDied() })
                Stop.RESPONSE_LOST, Stop.AFTER_COMMIT -> generator(provider)
                Stop.BEFORE_FILE -> generator(provider, onPut { throw WorkerDied() })
                Stop.BEFORE_COMMIT -> generator(provider, lines = afterInsert { throw WorkerDied() })
            },
        )
        assertEquals(if (stop == Stop.BEFORE_SUBMIT) 0 else 1, provider.sent.size)
        assertEquals(if (stop >= Stop.BEFORE_COMMIT) 1 else 0, objects().size)
        if (stop == Stop.AFTER_COMMIT) assertOneLine(plan) else assertNoRow()

        work.redispatch()
        assertEquals("SUCCEEDED", work.run(generator(provider)))
        assertEquals(1, provider.sent.size)
        assertOneLine(plan)
    }

    /** 산 결과를 기억하지 못하는 다른 프로세스에서 다시 낸 경우다. */
    @ParameterizedTest
    @EnumSource(Stop::class, names = ["RESPONSE_LOST", "BEFORE_FILE", "BEFORE_COMMIT"])
    fun `another process buys again only when a person redispatched a settled request without a file`(stop: Stop) {
        val plan = approve()
        val work = Work(plan)
        val first = Counting(if (stop == Stop.RESPONSE_LOST) Scenario.LOSE_RESPONSE else Scenario.SUCCEED)
        val stopped = when (stop) {
            Stop.BEFORE_FILE -> generator(first, onPut { throw StorageUnavailableException("끊김") })
            Stop.BEFORE_COMMIT -> generator(first, lines = afterInsert { throw WorkerDied() })
            else -> generator(first)
        }
        assertEquals("NEEDS_RECONCILIATION/UNCLASSIFIED_ERROR", work.run(stopped))
        assertNoRow()

        work.redispatch()
        val next = Counting()
        val status = work.run(generator(next))
        when (stop) {
            // 접수됐는지 모르는 요청을 사람이 닫기 전에는 보내지 않는다
            Stop.RESPONSE_LOST -> assertEquals("NEEDS_RECONCILIATION/UNCLASSIFIED_ERROR" to 0, status to next.sent.size)
            Stop.BEFORE_FILE -> assertEquals("SUCCEEDED" to 1, status to next.sent.size)
            else -> assertEquals("SUCCEEDED" to 0, status to next.sent.size)
        }
        if (stop == Stop.RESPONSE_LOST) assertNoRow() else assertOneLine(plan)
    }

    enum class Block { STORAGE, APPROVAL, PAUSED, REJECTED, LEDGER }

    /**
     * 앞 실행의 요청이 남은 작업을 사람이 다시 냈는데 또 막혔다. RETRY_WAIT 로 두면 사람 없이 한 번 더 사고,
     * 열린 요청을 두고 FAILED 로 끝나면 대조를 건너뛴다. 정산까지 끝났으면 끝내도 된다.
     */
    @ParameterizedTest
    @CsvSource(
        "UNKNOWN, STORAGE, NEEDS_RECONCILIATION/UNCLASSIFIED_ERROR",
        "UNKNOWN, APPROVAL, NEEDS_RECONCILIATION/UNCLASSIFIED_ERROR",
        "SETTLED, STORAGE, NEEDS_RECONCILIATION/UNCLASSIFIED_ERROR",
        "SETTLED, PAUSED, NEEDS_RECONCILIATION/UNCLASSIFIED_ERROR",
        "SETTLED, REJECTED, NEEDS_RECONCILIATION/UNCLASSIFIED_ERROR",
        "SETTLED, LEDGER, NEEDS_RECONCILIATION/UNCLASSIFIED_ERROR",
        "SETTLED, APPROVAL, FAILED/APPROVAL_STALE",
    )
    fun `a redispatched job that is blocked again never buys on its own`(
        left: RequestState, block: Block, expected: String, output: CapturedOutput,
    ) {
        val plan = approve()
        val work = Work(plan)
        work.leave(left)
        work.redispatch()
        if (block == Block.APPROVAL) script.decide(plan.revision)
        val pause = ProductionPause.Channel(channel)
        val unreadable = object : BudgetStore by budgets {
            override fun findUnreleasedRequest(jobId: UUID) = error("원장을 읽지 못함")
        }
        val broken = onOpen { throw StorageUnavailableException("끊김") }
        val blocked = when (block) {
            Block.STORAGE -> generator(Counting(), broken)
            // 저장소와 함께 원장까지 막혔다
            Block.LEDGER -> generator(Counting(), broken, ledger = BudgetLedger(unreadable, notifications))
            Block.REJECTED -> generator(Counting(Scenario.REJECT))
            // 시작한 뒤에 정지했다
            Block.PAUSED -> generator(Counting(), onOpen { pauses.change(pause, true) })
            Block.APPROVAL -> generator(Counting())
        }
        val seen = mutableListOf(work.run(blocked))

        // 장애가 풀렸다. 복구는 RETRY_WAIT 만 스스로 다시 낸다
        pauses.change(pause, false)
        val recovered = Counting()
        if (seen.last().startsWith("RETRY_WAIT")) {
            work.redispatch()
            seen += work.run(generator(recovered))
        }
        assertEquals(listOf(expected) to 0, seen to recovered.sent.size)
        assertEquals(listOf(left.name), account.states() - "RELEASED")
        // 작업에 남는 코드는 모두 같아 막힌 이유는 로그로만 안다
        val reason = when (block) {
            Block.STORAGE -> "NARRATION_UNAVAILABLE"
            Block.PAUSED -> "PRODUCTION_PAUSED"
            Block.REJECTED -> "PROVIDER_REJECTED"
            Block.APPROVAL -> "APPROVAL_STALE".takeIf { left == RequestState.UNKNOWN }
            Block.LEDGER -> null
        }
        reason?.let { assertTrue(output.all.lines().any { line -> " WARN " in line && "errorCode=$it" in line }, it) }
    }

    /** 줄은 이미 있으니 끝내지만, 앞에 낸 요청과 예약은 사람이 닫아야 한다. */
    @Test
    fun `a line saved by another job ends the job and reports its open request`(output: CapturedOutput) {
        val plan = approve()
        val work = Work(plan)
        work.leave(RequestState.UNKNOWN)
        val open = jdbc.sql("SELECT id FROM provider_requests WHERE account_id = ?").param(account.id).query(UUID::class.java).single()
        val other = TestAccount(jdbc, model = "fake").also { it.openPool("1000") }
        assertEquals("SUCCEEDED", Work(plan, payer = other).run(generator(Counting())))

        work.redispatch()
        val next = Counting()
        assertEquals("SUCCEEDED" to 0, work.run(generator(next)) to next.sent.size)
        assertOneLine(plan)
        assertTrue(output.all.lines().any { " WARN " in it && "$open" in it }, "열린 요청을 알리지 않았다")
    }

    /** 저장소에 닿지 못하면 사지 않는다. 산 뒤에 저장하지 못하는 일을 줄인다. */
    @Test
    fun `an unavailable storage is retried before anything is bought`() {
        val plan = approve()
        val provider = Counting()
        val work = Work(plan)
        val broken = generator(provider, onOpen { throw StorageUnavailableException("끊김") })
        assertEquals("RETRY_WAIT/NARRATION_UNAVAILABLE", work.run(broken))
        assertEquals(0 to emptyList<String>(), provider.sent.size to account.states())
        work.redispatch()
        assertEquals("SUCCEEDED", work.run(generator(provider)))
        assertEquals(1, provider.sent.size)
    }

    /** 파일이 있으므로 정산된 요청이 있어도 자동으로 다시 실행한다. 그 실행은 공급사를 전혀 부르지 않는다. */
    @Test
    fun `a rolled back save is retried from the stored file`() {
        val plan = approve()
        val work = Work(plan)
        jdbc.whileFailing("INSERT", "narration_lines", "NEW.channel_id = '$channel'") {
            assertEquals("RETRY_WAIT/NARRATION_NOT_SAVED", work.run(generator(Counting())))
            work.redispatch()
            assertEquals("RETRY_WAIT/NARRATION_NOT_SAVED", work.run(generator(Counting())))
        }
        assertNoRow()
        work.redispatch()
        val next = Counting()
        assertEquals("SUCCEEDED", work.run(generator(next)))
        assertEquals(0 to 1, next.sent.size to account.states().size)
        assertOneLine(plan)
    }

    @Test
    fun `a lost response of the file or the commit is resolved by looking`() {
        val plan = approve()
        val work = Work(plan)
        val stored = object : ObjectStorage by storage {
            override fun putIfAbsent(key: FinalKey, body: InputStream, length: Long, mediaType: String, timeout: Duration): Boolean {
                storage.putIfAbsent(key, body, length, mediaType, timeout)
                throw StorageUnavailableException("응답 유실")
            }
        }
        assertEquals("NEEDS_RECONCILIATION/UNCLASSIFIED_ERROR", work.run(generator(Counting(), stored)))
        assertNoRow()

        work.redispatch()
        val next = Counting()
        val committed = object : TransactionOperations {
            override fun <T> execute(action: TransactionCallback<T>): T {
                transactions.execute(action)
                error("커밋 응답 유실")
            }
        }
        assertEquals("SUCCEEDED", work.run(generator(next, transactions = committed)))
        assertEquals(0, next.sent.size)
        assertOneLine(plan)
    }

    /** P3-20. 화면 문구만 바꾸면 하나도 사지 않고, 사전을 바꾸면 읽는 문구가 달라진 줄만 산다. */
    @Test
    fun `only lines that read differently are bought`() {
        val provider = Counting()
        fun generateAll(plan: Plan) = (1..3).forEach { assertEquals("SUCCEEDED", Work(plan, it).run(generator(provider))) }
        generateAll(approve())
        generateAll(approve(draft.withScene(1) { copy(caption = "마침") }))
        assertEquals(listOf("첫 줄입니다", "둘째 줄입니다", "끝입니다"), provider.sent.map { it.spokenText })

        generateAll(approve(draft.withScene(0) { copy(narration = "첫 줄입니다\n바꾼 줄입니다") }))
        dictionaries.save(actor, channel, 0, PronunciationDictionary(mapOf("끝입니다" to "여기까지입니다")), "trace")
        generateAll(approve())
        assertEquals(listOf("바꾼 줄입니다", "여기까지입니다"), provider.sent.drop(3).map { it.spokenText })
        assertEquals(5 to 5, jdbc.count("narration_lines WHERE channel_id = ?", channel) to objects().size)
    }

    /** P3-21. 다른 음색이나 다른 계정으로 바꾸지 않는다. */
    @Test
    fun `an exhausted quota sends nothing and is not replaced by another voice`() {
        account = TestAccount(jdbc, model = "fake")
        pool = account.openPool("3")
        val provider = Counting()
        assertEquals("FAILED/BUDGET_EXHAUSTED", Work(approve()).run(generator(provider)))
        assertEquals(emptyList<SpeechInput>() to emptyList<String>(), provider.sent to account.states())
        assertNothingStored()
    }

    /** P3-21 */
    @Test
    fun `a real voice waits for a fresh observation and keeps its rights open`() {
        account = TestAccount(jdbc, SourceMode.OFFICIAL_API, provider = "GOOGLE", model = "chirp3-hd")
        pool = account.openPool("1000")
        useVoice("chirp3-hd-kore")
        // 화면에서 고를 수 없는 음색은 승인도 받지 않으므로 결정을 SQL 로 넣는다
        val plan = approve { revision ->
            val hash = scriptSubjectHash(revision, evidenceApprovalId = null)
            jdbc.insertDecision(
                channel, revision.id, revision.revisionNo, hash, no = 1, "APPROVE", actor.userId, jdbc.approvedSettings(channel),
            )
        }
        FakeSpeechServer().use { server ->
            val work = Work(plan)
            val generator = generator(GoogleChirpProvider(server, clock))
            assertEquals("FAILED/BUDGET_OBSERVATION_MISSING", work.run(generator))
            ledger.observe(pool, "1000".toBigDecimal(), BUDGET_NOW - Duration.ofHours(25), BUDGET_NOW)
            work.redispatch()
            assertEquals("FAILED/BUDGET_OBSERVATION_STALE", work.run(generator))
            assertEquals(emptyList<String>(), server.calls)

            ledger.observe(pool, "1000".toBigDecimal(), BUDGET_NOW, BUDGET_NOW)
            server.reply("""{"audioContent":"${Base64.getEncoder().encodeToString(wav(24_000, sample = -32_768))}"}""")
            work.redispatch()
            assertEquals("SUCCEEDED", work.run(generator))
            assertEquals(1, server.calls.size)
        }
        val saved = assertOneLine(plan)
        assertEquals(listOf("OFFICIAL_API", "REVIEW_REQUIRED"), listOf("source_mode", "rights_status").map(saved::get))
        assertEquals(1000 to 23_197, saved["duration_ms"] to peak(storedBytes()))
    }

    @Test
    fun `an approval that is no longer effective sends nothing`() {
        val plan = approve()
        val provider = Counting()
        val work = Work(plan)
        // 처음 확인한 뒤 보내기 전에 다시 승인했다
        val replacing = generator(provider, onOpen { script.decide(plan.revision) })
        assertEquals("FAILED/APPROVAL_STALE", work.run(replacing))
        assertEquals("FAILED/APPROVAL_STALE", Work(plan).run(generator(provider)))
        assertEquals(emptyList<SpeechInput>() to emptyList<String>(), provider.sent to account.states())
        assertNothingStored()
    }

    /** 처음 확인한 뒤 보내기 전에 근거의 승인만 끝났다. 대본의 결정은 그대로다. */
    @Test
    fun `a linked script whose evidence is no longer approved sends nothing`() {
        val claim = script.research(1).first()
        script.decideEvidence()
        script.edit(draft)
        val linked = script.link(ClaimEntry(ClaimPlace(ClaimTarget.TITLE), claim))
        val plan = Plan(linked, script.decide(linked), plans.plan(channel, linked.id))
        val provider = Counting()
        val rejecting = generator(provider, onOpen { script.decideEvidence(ApprovalDecision.REJECT) })
        assertEquals("FAILED/APPROVAL_STALE", Work(plan).run(rejecting))
        assertEquals(emptyList<SpeechInput>() to emptyList<String>(), provider.sent to account.states())
        assertNothingStored()
    }

    /** P3-36. 대본을 고치지 않고 다시 승인해도 실행 중이던 줄은 보내지 않는다. */
    @Test
    fun `a running line stops before it is sent when the script is approved again`() {
        val plan = approve()
        val provider = Counting()
        val replacing = generator(provider, onOpen { script.reapproveWithOtherVoice(plan.revision) })
        assertEquals("FAILED/APPROVAL_STALE", Work(plan).run(replacing))
        assertEquals(emptyList<SpeechInput>() to emptyList<String>(), provider.sent to account.states())
        assertNothingStored()
    }

    /** P3-36. 결과를 모르는 요청과 그 예약은 다시 승인해도 사람이 닫는다. 새 승인의 작업이 이어받지 않는다. */
    @Test
    fun `approving again leaves an unresolved line and its reservation as they were`() {
        val plan = approve()
        val work = Work(plan)
        work.leave(RequestState.UNKNOWN)
        fun rows() = listOf("jobs WHERE id = '${work.jobId}'", "provider_requests WHERE account_id = '${account.id}'").map {
            jdbc.sql("SELECT to_jsonb(r)::text FROM (SELECT * FROM $it) r").query(String::class.java).single()
        } + jdbc.poolUsage(pool)
        val before = rows()
        script.reapproveWithOtherVoice(plan.revision)
        assertEquals(before, rows())

        // 사람이 다시 내도 앞의 승인이라 보내지 않는다
        work.redispatch()
        val next = Counting()
        assertEquals("NEEDS_RECONCILIATION/UNCLASSIFIED_ERROR" to 0, work.run(generator(next)) to next.sent.size)
        assertEquals(before.drop(1), rows().drop(1))
    }
    @Test
    fun `a line that is not in this channel's track is refused`() {
        val plan = approve()
        val provider = Counting()
        assertEquals("FAILED/NARRATION_LINE_NOT_FOUND", Work(plan, lineNo = 4).run(generator(provider)))
        assertEquals("FAILED/NARRATION_LINE_NOT_FOUND", Work(plan, trackId = UUID.randomUUID()).run(generator(provider)))
        assertEquals(0, provider.sent.size)
    }

    /** 계획한 뒤 음색 표나 등록한 공급사가 바뀌었다. 보내면 산 음성을 줄에서 찾지 못한다. */
    @Test
    fun `a plan that no longer matches the voice or the provider sends nothing`() {
        val plan = approve()
        val outdated = object : NarrationTrackStore by tracks {
            override fun find(channelId: UUID, trackId: UUID) = tracks.find(channelId, trackId)?.let { track ->
                track.copy(
                    lines = track.lines.map {
                        NarrationLine.stored(it.lineNo, it.sceneId, it.displayText, it.narrationText, it.spokenText, "0".repeat(64))
                    },
                )
            }
        }
        val provider = Counting()
        assertEquals("FAILED/NARRATION_PLAN_OUTDATED", Work(plan).run(generator(provider, tracks = outdated)))
        assertEquals(0, provider.sent.size)

        val silent = object : ProviderPort by FakeProvider() {
            override fun capabilities() = setOf(Capability.IMAGE)
        }
        FakeSpeechServer().use { server ->
            for (other in listOf(FakeProvider(model = "other"), silent, GoogleChirpProvider(server, clock))) {
                assertEquals("FAILED/SPEECH_PROVIDER_MISMATCH", Work(plan).run(generator(other)))
            }
            assertEquals(emptyList<String>() to emptyList<String>(), server.calls to account.states())
        }
        assertNothingStored()
    }

    @Test
    fun `a saved line with another text or voice is not used`() {
        val plan = approve()
        assertEquals("SUCCEEDED", Work(plan).run(generator(Counting())))
        val provider = Counting()
        for (change in listOf<NarrationRecording.() -> NarrationRecording>({ copy(spokenText = "다른 문장") }, { copy(voiceId = "other") })) {
            val conflicting = object : NarrationLineStore by lines {
                override fun find(channelId: UUID, lineKey: String) = lines.find(channelId, lineKey)?.change()
            }
            assertEquals("FAILED/NARRATION_LINE_CONFLICT", Work(plan).run(generator(provider, lines = conflicting)))
        }
        assertEquals(0, provider.sent.size)
    }

    /** 뒤에 온 작업은 보내지 않고 물러났다가, 앞의 작업이 저장한 줄을 읽는다. */
    @Test
    fun `two jobs making the same line submit once`() {
        val plan = approve()
        val late = Work(plan)
        val provider = Counting()
        var refused: String? = null
        val sending = object : ProviderPort by provider {
            override fun submit(prepared: PreparedRequest): Submission {
                refused = CompletableFuture.supplyAsync { late.run(generator(provider)) }.get(30, TimeUnit.SECONDS)
                return provider.submit(prepared)
            }
        }
        assertEquals("SUCCEEDED", Work(plan).run(generator(sending)))
        assertEquals("RETRY_WAIT/SAME_INPUT_REQUEST_OPEN", refused)
        late.redispatch()
        assertEquals("SUCCEEDED", late.run(generator(provider)))
        assertEquals(1, provider.sent.size)
        assertOneLine(plan)
    }

    /** 결과를 모르는 요청은 접수됐을 수 있다. 새 작업을 만들어도 사람이 대조하기 전에는 사지 않는다. */
    @Test
    fun `another job's unanswered request keeps the line from being bought`() {
        val plan = approve()
        val lost = Counting(Scenario.LOSE_RESPONSE)
        val first = Work(plan)
        assertEquals("NEEDS_RECONCILIATION/UNCLASSIFIED_ERROR", first.run(generator(lost)))

        val late = Work(plan)
        val provider = Counting()
        val seen = List(3) { late.run(generator(provider)).also { late.redispatch() } }
        assertEquals(listOf("RETRY_WAIT", "RETRY_WAIT", "FAILED").map { "$it/SAME_INPUT_REQUEST_OPEN" }, seen)
        first.redispatch()
        assertEquals("SUCCEEDED", first.run(generator(lost)))
        assertEquals("SUCCEEDED", late.run(generator(provider)))
        assertEquals(0 to 1, provider.sent.size to lost.sent.size)
        assertOneLine(plan)
    }

    /** 정산한 요청은 열려 있지 않다. 그 파일이 저장되기 전에 온 작업은 한 번 더 사고, 파일과 줄은 하나로 모인다. */
    @Test
    fun `a job that comes between the settlement and the file buys once more`() {
        val plan = approve()
        val between = Work(plan)
        val provider = Counting()
        val slow = generator(provider, onPut { assertEquals("SUCCEEDED", between.run(generator(provider))) })
        assertEquals("SUCCEEDED", Work(plan).run(slow))
        assertEquals(2, provider.sent.size)
        assertOneLine(plan)
    }

    enum class Lost { FLAG, DATABASE, INTERRUPT }

    @ParameterizedTest
    @EnumSource(Lost::class)
    fun `a lost lease sends nothing`(lost: Lost) {
        val provider = Counting()
        val work = Work(approve())
        val running = work.accept()
        val lease = Lease()
        if (lost == Lost.FLAG) lease.lost = true
        if (lost == Lost.DATABASE) work.takeAway()
        // 종료할 때는 lease 가 남은 채 interrupt 만 걸린다. 저장소를 읽은 뒤에 걸려도 보내지 않는다
        val storage = onOpen(after = { if (lost == Lost.INTERRUPT) Thread.currentThread().interrupt() })
        assertThrows(NarrationLeaseLostException::class.java) { work.generate(generator(provider, storage), running, lease) }
        assertEquals(lost == Lost.INTERRUPT, Thread.interrupted())
        assertEquals(emptyList<SpeechInput>() to emptyList<String>(), provider.sent to account.states())
        assertNothingStored()
    }

    /** 이미 산 음성의 파일은 남겨 다음 실행이 쓴다. 행은 lease 를 가진 실행만 쓴다. */
    @Test
    fun `a lease lost after buying keeps the file and writes no row`() {
        val plan = approve()
        val work = Work(plan)
        val running = work.accept()
        val generator = generator(Counting(), onPut { work.takeAway() })
        assertThrows(NarrationLeaseLostException::class.java) { work.generate(generator, running) }
        assertNoRow()

        work.redispatch()
        val next = Counting()
        assertEquals("SUCCEEDED", work.run(generator(next)))
        assertEquals(0, next.sent.size)
        assertOneLine(plan)
    }

    enum class Interrupt { LEASE_LOST, SHUTDOWN }

    /** 실제 실행기가 파일을 저장하는 도중에 끊는다. 산 음성은 남기고, 결과를 버릴 실행은 행을 쓰지 않는다. */
    @ParameterizedTest
    @EnumSource(Interrupt::class)
    fun `an interrupted run keeps the voice it bought and writes no row`(cause: Interrupt) {
        val plan = approve()
        val work = Work(plan)
        val saving = CountDownLatch(1)
        val generator = generator(
            Counting(),
            onPut {
                if (saving.count > 0) {
                    if (cause == Interrupt.LEASE_LOST) work.takeAway()
                    saving.countDown()
                    val deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos()
                    while (!Thread.currentThread().isInterrupted && System.nanoTime() < deadline) Thread.onSpinWait()
                }
            },
        )
        val slots = ExecutionSlots(1)
        JobRunner(
            heartbeat = { job -> transactions.execute { completion.heartbeat(job) } == true },
            completion::succeed, { job, failure -> completion.fail(job, failure) != null },
            leaseTtl = Duration.ofSeconds(60), heartbeatInterval = Duration.ofMillis(100), shutdownGrace = Duration.ZERO,
            heartbeatThreads = 1,
        ).use { runner ->
            val handler = RecordingHandler { job, lease -> work.generate(generator, job, lease) }
            runner.start(work.accept(), handler, checkNotNull(slots.tryReserve()))
            assertTrue(saving.await(20, TimeUnit.SECONDS))
            if (cause == Interrupt.SHUTDOWN) runner.close()
            eventually { slots.tryReserve() != null }
        }
        assertEquals(1, objects().size)
        assertNoRow()

        if (cause == Interrupt.SHUTDOWN) work.takeAway()
        work.redispatch()
        val next = Counting()
        assertEquals("SUCCEEDED" to 0, work.run(generator(next)) to next.sent.size)
        assertOneLine(plan)
    }

    /** 회수된 실행은 기다리기를 멈추고, 다음 실행이 같은 요청의 결과를 받는다. */
    @Test
    fun `a lease lost while waiting leaves the request to the next run`() {
        val plan = approve()
        val work = Work(plan)
        val running = work.accept()
        val lease = Lease()
        val provider = Counting()
        val waiting = object : ProviderPort by provider {
            override fun poll(ref: ProviderRequestRef): ProviderStatus {
                work.takeAway()
                lease.lost = true
                return ProviderStatus.ACCEPTED
            }
        }
        assertThrows(NarrationLeaseLostException::class.java) { work.generate(generator(waiting), running, lease) }
        assertNothingStored()

        work.redispatch()
        assertEquals("SUCCEEDED", work.run(generator(provider)))
        assertEquals(1, provider.sent.size)
        assertOneLine(plan)
    }

    @Test
    fun `an accepted request is asked again until it ends`() {
        val done = FakeProvider()
        val slow = object : ProviderPort by done {
            private var asked = 0
            override fun poll(ref: ProviderRequestRef) = if (++asked < 4) ProviderStatus.ACCEPTED else done.poll(ref)
        }
        val plan = approve()
        assertEquals("SUCCEEDED", Work(plan).run(generator(slow)))
        assertOneLine(plan)

        // 끝나지 않으면 다시 보내지 않고 사람을 기다린다. 다시 내도 같은 요청을 묻는다
        val stuck = Counting(Scenario.STAY_ACCEPTED)
        val work = Work(plan, lineNo = 2)
        assertEquals("NEEDS_RECONCILIATION/UNCLASSIFIED_ERROR", work.run(generator(stuck)))
        work.redispatch()
        assertEquals("NEEDS_RECONCILIATION/UNCLASSIFIED_ERROR", work.run(generator(stuck)))
        assertEquals(1, stuck.sent.size)
        assertOneLine(plan)
    }

    enum class Bad(val code: String) {
        TOO_LONG("SPEECH_TOO_LONG"), NOT_WAV("SPEECH_UNREADABLE"), FAILED("SPEECH_FAILED");

        fun provider(usageKnown: Boolean = true) = when (this) {
            TOO_LONG -> Counting(audio = wav(60 * 8_000 + 1, rate = 8_000), usageKnown = usageKnown)
            NOT_WAV -> Counting(audio = "OggS".toByteArray(), usageKnown = usageKnown)
            FAILED -> Counting(Scenario.FAIL, usageKnown = usageKnown)
        }
    }

    /** 정산까지 끝나 결과가 확정됐다. 자동으로 다시 사지 않는다. */
    @ParameterizedTest
    @EnumSource(Bad::class)
    fun `a result that cannot be stored stops without buying again`(bad: Bad) {
        val provider = bad.provider()
        assertEquals("FAILED/${bad.code}", Work(approve()).run(generator(provider)))
        assertEquals(1 to listOf("SETTLED"), provider.sent.size to account.states())
        assertNothingStored()
    }

    /** 얼마를 썼는지 모르는 요청은 열린 채 남는다. FAILED 로 끝내면 사람이 대조할 기회가 없다. */
    @ParameterizedTest
    @EnumSource(Bad::class)
    fun `a bad result of unknown usage waits for a person`(bad: Bad) {
        val provider = bad.provider(usageKnown = false)
        assertEquals("NEEDS_RECONCILIATION/UNCLASSIFIED_ERROR", Work(approve()).run(generator(provider)))
        assertEquals(1 to listOf("UNKNOWN"), provider.sent.size to account.states())
        assertNothingStored()
    }

    @Test
    fun `sixty seconds is the longest line`() {
        val plan = approve()
        assertEquals("SUCCEEDED", Work(plan).run(generator(Counting(audio = wav(60 * 8_000, rate = 8_000)))))
        assertEquals(60_000, assertOneLine(plan)["duration_ms"])
    }

    /** 사람이 확인해야 할 파일이다. 새로 사도 그 자리에 저장할 수 없다. */
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a file that is not a WAV in its place is neither used nor bought again`(beforeSubmit: Boolean) {
        val plan = approve()
        val key = FinalKey(channel, narrationAssetId(channel, plan.track.lines.first().lineKey), "wav")
        fun occupy() {
            storage.putIfAbsent(key, "OggS".byteInputStream(), 4, "audio/wav", Duration.ofSeconds(10))
        }
        if (beforeSubmit) occupy()
        val provider = Counting()
        assertEquals("FAILED/NARRATION_FILE_UNREADABLE", Work(plan).run(generator(provider, onPut { occupy() })))
        assertEquals(if (beforeSubmit) 0 else 1, provider.sent.size)
        assertNoRow()
    }

    private class Plan(val revision: RevisionSummary, val approval: UUID, val track: NarrationTrack) {
        fun text(lineNo: Int) = track.lines[lineNo - 1].spokenText
    }

    /** 내용이 같으면 새 revision 이 생기지 않아 제목을 매번 바꾼다. */
    private fun approve(draft: RevisionDraft = this.draft, decide: (RevisionSummary) -> UUID = { script.decide(it) }): Plan {
        val revision = script.edit(draft.copy(title = "제목 ${UUID.randomUUID()}"))
        return Plan(revision, decide(revision), plans.plan(channel, revision.id))
    }

    /** 화면에서 아직 고를 수 없는 음색도 넣는다. */
    private fun useVoice(voiceId: String) {
        val current = checkNotNull(settings.findCurrent(channel))
        settings.insert(channel, current.version + 1, current.values.copy(voiceId = voiceId), actor.userId)
    }

    /** 줄 하나를 만드는 작업. 작업 실행기처럼 수락하고 끝을 적는다. */
    private inner class Work(
        plan: Plan, private val lineNo: Int = 1, private val trackId: UUID = plan.track.id, private val payer: TestAccount = account,
    ) {
        private val job = script.start(plan.revision, plan.approval, type = JobType.NARRATION_LINE)
        private var generation = 1
        val jobId: UUID get() = job.id

        fun accept(): AcceptedJob =
            locked { jobs.startAttempt(job.id, generation, "test-worker", Duration.ofSeconds(60), UUID.randomUUID()) }

        fun generate(generator: NarrationLineGenerator, running: AcceptedJob, lease: Lease = Lease()) =
            generator.generate(running, lease, payer.id, trackId, lineNo)

        /** `상태/오류`. 성공하면 상태만 돌려준다. */
        fun run(generator: NarrationLineGenerator): String {
            val running = accept()
            val failure = runCatching { generate(generator, running) }.exceptionOrNull()
            locked { if (failure == null) completion.succeed(running) else completion.fail(running, failure) }
            return jdbc.sql("SELECT concat_ws('/', status, last_error_code) FROM jobs WHERE id = ?").param(job.id)
                .query(String::class.java).single()
        }

        /** 첫 실행이 줄도 파일도 없이 [state] 의 요청만 남긴다. */
        fun leave(state: RequestState) {
            val generator = when (state) {
                RequestState.UNKNOWN -> generator(Counting(Scenario.LOSE_RESPONSE))
                RequestState.SETTLED -> generator(Counting(), onPut { throw StorageUnavailableException("끊김") })
                else -> error("만들지 않는 상태입니다: $state")
            }
            assertEquals("NEEDS_RECONCILIATION/UNCLASSIFIED_ERROR", run(generator))
            assertEquals(listOf(state.name), payer.states())
        }

        /** 끝을 적지 못하고 죽었다. lease 가 끝나면 복구가 [takeAway] 처럼 바꾼다(P1-17). */
        fun die(generator: NarrationLineGenerator) {
            val running = accept()
            runCatching { generate(generator, running) }
            takeAway()
        }

        fun takeAway() {
            locked { jobs.stop(job.id, JobStatus.RUNNING, JobStatus.NEEDS_RECONCILIATION, "LEASE_EXPIRED") }
        }

        /** RETRY_WAIT 면 복구가, 그 밖에는 OWNER 가 낸다. */
        fun redispatch() {
            generation = locked { jobs.redispatch(job.id) }.dispatchGeneration
        }

        private fun <T : Any> locked(change: () -> T?): T = checkNotNull(
            transactions.execute {
                jobs.lock(job.id)
                change()
            },
        )
    }

    /** 가짜 공급사가 받은 요청을 순서대로 남긴다. [audio] 를 주면 그 음성을 돌려준다. */
    class Counting(
        scenario: Scenario = Scenario.SUCCEED, private val audio: ByteArray? = null, private val usageKnown: Boolean = true,
    ) : ProviderPort {
        private val real = FakeProvider(scenario)
        val sent = CopyOnWriteArrayList<SpeechInput>()

        override fun capabilities() = real.capabilities()
        override fun prepare(request: ProviderRequest) = real.prepare(request)
        override fun submit(prepared: PreparedRequest): Submission {
            sent += prepared.request.input as SpeechInput
            return real.submit(prepared)
        }
        override fun poll(ref: ProviderRequestRef) = real.poll(ref)
        override fun find(requestKey: String) = real.find(requestKey)
        override fun collect(ref: ProviderRequestRef) = real.collect(ref).let { result ->
            ProviderResult(
                if (audio == null) result.artifacts else listOf(Artifact("audio/wav", audio)),
                if (usageKnown) result.receipt else result.receipt.copy(actual = null, outcome = UsageOutcome.UNKNOWN),
            )
        }
    }

    private val clock = Clock.fixed(BUDGET_NOW, ZoneOffset.UTC)

    private fun generator(
        provider: ProviderPort,
        storage: ObjectStorage = this.storage,
        lines: NarrationLineStore = this.lines,
        tracks: NarrationTrackStore = this.tracks,
        transactions: TransactionOperations = this.transactions,
        ledger: BudgetLedger = this.ledger,
    ) = NarrationLineGenerator(
        approvals, tracks, lines, GeneratedAssets(assets, storage), provider, ProviderCalls(ledger, provider, gate, clock),
        completion, transactions, pollInterval = Duration.ofMillis(10), maxWait = Duration.ofMillis(300),
    )

    private fun onOpen(after: () -> Unit = {}, before: () -> Unit = {}) = object : ObjectStorage by storage {
        override fun open(key: ObjectKey, range: ByteRange?): InputStream {
            before()
            return try {
                storage.open(key, range)
            } finally {
                after()
            }
        }
    }

    private fun onPut(before: () -> Unit) = object : ObjectStorage by storage {
        override fun putIfAbsent(key: FinalKey, body: InputStream, length: Long, mediaType: String, timeout: Duration): Boolean {
            before()
            return storage.putIfAbsent(key, body, length, mediaType, timeout)
        }
    }

    private fun afterInsert(after: () -> Unit) = object : NarrationLineStore by lines {
        override fun insert(channelId: UUID, voice: SpeechVoice, recording: NarrationRecording) {
            lines.insert(channelId, voice, recording)
            after()
        }
    }

    private fun objects() = TestMinio.objects("channels/$channel/")

    private fun storedBytes(): ByteArray =
        TestMinio.storage().open(FinalKey(channel, lineRow()["asset_id"] as UUID, "wav")).use { it.readAllBytes() }

    private fun lineRow(): Map<String, Any?> = jdbc.sql(
        """
        SELECT n.line_key, n.voice_id, n.spoken_text, n.asset_id, n.duration_ms, n.source_mode, a.rights_status, a.status,
            a.source_mode AS asset_mode, a.object_key, a.sha256, a.size_bytes, a.duration_ms AS asset_ms
        FROM narration_lines n JOIN assets a ON a.id = n.asset_id WHERE n.channel_id = ?
        """,
    ).param(channel).query().singleRow()

    /** 첫 줄의 음성이 하나뿐이고 행이 실제 object 와 맞는다. */
    private fun assertOneLine(plan: Plan): Map<String, Any?> {
        val row = lineRow()
        val line = plan.track.lines.first()
        assertEquals(
            listOf(line.lineKey, plan.track.voiceId, line.spokenText), listOf("line_key", "voice_id", "spoken_text").map(row::get),
        )
        assertEquals(1, jdbc.count("assets WHERE channel_id = ?", channel))
        val stored = objects().single()
        val bytes = storedBytes()
        assertEquals(
            listOf("READY", stored.key(), sha256Hex(bytes), bytes.size.toLong(), row["duration_ms"], row["source_mode"]),
            listOf("status", "object_key", "sha256", "size_bytes", "asset_ms", "asset_mode").map(row::get),
        )
        return row
    }

    private fun assertNoRow() = assertEquals(
        listOf(0, 0), listOf("narration_lines", "assets").map { jdbc.count("$it WHERE channel_id = ?", channel) },
    )

    private fun assertNothingStored() {
        assertNoRow()
        assertEquals(0, objects().size)
    }

    private companion object {
        /** 16비트 모노. 모든 샘플이 [sample] 이다. */
        fun wav(frames: Int, rate: Int = 24_000, sample: Int = 0): ByteArray {
            val size = frames * 2
            val wav = ByteBuffer.allocate(44 + size).order(ByteOrder.LITTLE_ENDIAN)
            wav.put("RIFF".toByteArray()).putInt(36 + size).put("WAVEfmt ".toByteArray()).putInt(16)
            wav.putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
            wav.put("data".toByteArray()).putInt(size)
            repeat(frames) { wav.putShort(sample.toShort()) }
            return wav.array()
        }

        fun peak(wav: ByteArray): Int {
            val samples = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
            return (44 until wav.size step 2).maxOf { abs(samples.getShort(it).toInt()) }
        }
    }
}
