package foundry.domainlayer.production.application.service

import foundry.domainlayer.asset.application.port.out.AssetReferenceKind
import foundry.domainlayer.asset.application.port.out.AssetStore
import foundry.domainlayer.asset.application.service.AssetRetentionCheck
import foundry.domainlayer.asset.application.service.GeneratedAssets
import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.budget.application.service.BudgetLedger
import foundry.domainlayer.budget.application.service.ProviderCalls
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.job.application.port.out.JobStore
import foundry.domainlayer.job.application.port.out.Lease
import foundry.domainlayer.job.application.port.out.OutboxStore
import foundry.domainlayer.job.application.port.out.ProductionPauseStore
import foundry.domainlayer.job.application.port.out.ProviderSubmissionGate
import foundry.domainlayer.job.application.service.JobCompletion
import foundry.domainlayer.job.application.service.JobIntake
import foundry.domainlayer.job.domain.model.AcceptedJob
import foundry.domainlayer.job.domain.model.JobRevision
import foundry.domainlayer.job.domain.model.JobStatus
import foundry.domainlayer.job.domain.model.JobType
import foundry.domainlayer.job.domain.model.NewJob
import foundry.domainlayer.job.domain.model.PermanentJobException
import foundry.domainlayer.job.domain.model.ProductionPause
import foundry.domainlayer.production.application.port.out.SceneAssetStore
import foundry.domainlayer.production.domain.model.Production
import foundry.domainlayer.production.domain.model.SceneAssetJob
import foundry.domainlayer.production.domain.model.SceneStep
import foundry.domainlayer.production.domain.model.SceneStep.IMAGE
import foundry.domainlayer.production.domain.model.SceneStep.VIDEO
import foundry.domainlayer.provider.adapter.out.fake.FakeProvider
import foundry.domainlayer.provider.adapter.out.fake.FakeProvider.Scenario
import foundry.domainlayer.provider.application.port.out.ProviderPort
import foundry.domainlayer.provider.domain.model.Artifact
import foundry.domainlayer.provider.domain.model.Capability
import foundry.domainlayer.provider.domain.model.ImageInput
import foundry.domainlayer.provider.domain.model.PreparedRequest
import foundry.domainlayer.provider.domain.model.ProviderInput
import foundry.domainlayer.provider.domain.model.ProviderRequest
import foundry.domainlayer.provider.domain.model.ProviderRequestRef
import foundry.domainlayer.provider.domain.model.ProviderResult
import foundry.domainlayer.provider.domain.model.ProviderStatus
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.provider.domain.model.Submission
import foundry.domainlayer.provider.domain.model.UsageOutcome
import foundry.domainlayer.provider.domain.model.UsageUnit
import foundry.domainlayer.provider.domain.model.VideoInput
import foundry.domainlayer.storage.application.port.out.ObjectStorage
import foundry.domainlayer.storage.domain.model.ByteRange
import foundry.domainlayer.storage.domain.model.FinalKey
import foundry.domainlayer.storage.domain.model.ObjectKey
import foundry.domainlayer.storage.domain.model.ObjectMissingException
import foundry.domainlayer.storage.domain.model.StorageUnavailableException
import foundry.support.BUDGET_NOW
import foundry.support.ReviewedProduction
import foundry.support.StorageApiTest
import foundry.support.TestAccount
import foundry.support.TestMinio
import foundry.support.addChannel
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.blocksAnother
import foundry.support.count
import foundry.support.eventually
import foundry.support.scenePromptDraft
import foundry.support.whileFailing
import foundry.support.withScene
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DataSourceUtils
import org.springframework.transaction.support.TransactionCallback
import org.springframework.transaction.support.TransactionOperations
import org.springframework.transaction.support.TransactionTemplate
import java.io.InputStream
import java.nio.ByteBuffer
import java.time.Clock
import java.time.Duration
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/** 음성이 정한 장면의 길이. 승인한 5초보다 길다. */
private const val SCENE_MS = 6_500

private const val UNRESOLVED = "NEEDS_RECONCILIATION/UNCLASSIFIED_ERROR"

/** 머리만 있는 MP4. */
private fun clip(durationMs: Int): ByteArray {
    fun box(type: String, body: ByteArray) =
        ByteBuffer.allocate(8 + body.size).putInt(8 + body.size).put(type.toByteArray()).put(body).array()
    val header = ByteBuffer.allocate(20).putInt(0).putInt(0).putInt(0).putInt(1000).putInt(durationMs).array()
    return box("ftyp", "isom".toByteArray()) + box("moov", box("mvhd", header))
}

/** P3-48. 장면 하나를 어디에서 멈춰도 스스로는 한 번만 사고 행은 하나다. worker 가 부르는 길은 SceneAssetKafkaTest 가 본다. */
@StorageApiTest
class SceneAssetHandlerTest @Autowired constructor(
    private val jdbc: JdbcClient,
    private val beans: BeanFactory,
    private val transactions: TransactionTemplate,
    private val productions: Productions,
    private val scenes: SceneAssetStore,
    private val assets: AssetStore,
    private val storage: ObjectStorage,
    private val retention: AssetRetentionCheck,
    private val ledger: BudgetLedger,
    private val gate: ProviderSubmissionGate,
    private val pauses: ProductionPauseStore,
    private val intake: JobIntake,
    private val jobs: JobStore,
    private val dataSource: DataSource,
    outbox: OutboxStore,
    passwords: PasswordHasher,
) {
    private val owner = jdbc.addUser(passwords)
    private val actor = Actor(owner.id, owner.loginId, admin = false)
    private val channel = addChannel()
    private val completion = JobCompletion(jobs, outbox, Duration.ofSeconds(60))
    private val account = TestAccount(jdbc, model = "fake").apply { price(UsageUnit.SECONDS, capability = Capability.VIDEO) }
    private lateinit var reviewed: ReviewedProduction
    private lateinit var production: Production

    @BeforeEach
    fun accept() {
        listOf(UsageUnit.IMAGES, UsageUnit.SECONDS).forEach { account.pool("100", unit = it) }
        reviewed = ReviewedProduction(beans, actor, channel, scenePromptDraft())
        production = reviewed.start()
    }

    @Test
    fun `a scene becomes one picture and then one silent clip that starts from it`() {
        val provider = Counting()
        assertEquals("SUCCEEDED", Work(IMAGE).run(handler(provider)))
        assertEquals("SUCCEEDED", Work(VIDEO).run(handler(provider)))

        val (image, video) = saved(IMAGE) to saved(VIDEO)
        val fields = listOf("media_type", "duration_ms", "source_mode", "rights_status", "status", "width", "height")
        assertEquals(listOf("image/png", null, "MOCK", "NOT_PUBLISHABLE", "READY", 720, 1280), fields.map(image::get))
        // 음성이 정한 장면보다 길지만 파일의 실제 길이를 적는다. 렌더가 다르면 거절한다
        assertEquals(listOf("video/mp4", 15_000, "MOCK", "NOT_PUBLISHABLE", "READY", 720, 1280), fields.map(video::get))
        val clip = provider.sent[1] as VideoInput
        assertEquals(ImageInput("picture 1", 720, 1280), provider.sent[0])
        assertEquals(listOf("motion 1", 720, 1280, SCENE_MS), clip.run { listOf(prompt, width, height, durationMs) })
        assertArrayEquals(bytes(IMAGE), clip.image.bytes)
        assertEquals(listOf("SETTLED", "SETTLED"), account.states())

        // 다음 차례의 작업은 있는 결과를 그대로 쓴다
        listOf(IMAGE, VIDEO).forEach { assertEquals("SUCCEEDED", Work(it, round = 2).run(handler(Counting(Scenario.REJECT)))) }
        assertEquals(2 to 2, provider.sent.size to account.states().size)
        assertOne(IMAGE)
        assertOne(VIDEO)
    }

    /** P3-64. 이전 API 는 다시 쓰는 장면에도 작업을 넣는다. 결과 없이 끝내면 이전 worker 가 합성할 영상이 없다. */
    @Test
    fun `a job for a scene that reuses a video makes its own`() {
        val provider = Counting()
        listOf(IMAGE, VIDEO).forEach { assertEquals("SUCCEEDED", Work(it).run(handler(provider))) }
        val scene = reviewed.scenes[0]
        val reused = mapOf(scene to assetId(VIDEO))
        production = reviewed.start()
        transactions.executeWithoutResult { scenes.insertReuses(production, reused) }
        assertEquals(reused, productions.findGeneratedVideos(production))

        listOf(IMAGE, VIDEO).forEach { assertEquals("SUCCEEDED", Work(it).run(handler(provider))) }
        assertEquals(4, provider.sent.size)
        assertOne(IMAGE)
        assertEquals(mapOf(scene to assertOne(VIDEO)["asset_id"]), productions.findGeneratedVideos(production))
    }

    /** 앞 제작의 것이 돼도 지우지 않는다. */
    @Test
    fun `a generated file cannot be deleted`() {
        assertEquals("SUCCEEDED", Work(IMAGE).run(handler(Counting())))
        val asset = saved(IMAGE)["asset_id"] as UUID
        reviewed.start()
        val report = checkNotNull(transactions.execute { retention.recheck(actor, channel, asset) })
        assertEquals(false, report.eligibleForDeletion)
        val row = jdbc.sql("SELECT id FROM scene_assets WHERE channel_id = ?").param(channel).query(UUID::class.java).single()
        assertEquals(listOf(row), report.references.filter { it.kind == AssetReferenceKind.SCENE_ASSET }.map { it.id })
    }

    enum class Stop { BEFORE_SUBMIT, RESPONSE_LOST, BEFORE_FILE, BEFORE_COMMIT, AFTER_COMMIT }

    private class WorkerDied : Error()

    /** 끝을 적지 못하고 죽은 작업은 사람만 다시 낸다. 요청을 기억하는 공급사라면 그때도 다시 사지 않는다. */
    @ParameterizedTest
    @EnumSource(Stop::class)
    fun `a worker that died anywhere leaves one submission and one clip`(stop: Stop) {
        assertEquals("SUCCEEDED", Work(IMAGE).run(handler(Counting())))
        val provider = Counting(if (stop == Stop.RESPONSE_LOST) Scenario.LOSE_RESPONSE else Scenario.SUCCEED)
        val work = Work(VIDEO)
        work.die(
            when (stop) {
                Stop.BEFORE_SUBMIT -> handler(provider, onOpen { throw WorkerDied() })
                Stop.RESPONSE_LOST, Stop.AFTER_COMMIT -> handler(provider)
                Stop.BEFORE_FILE -> handler(provider, onPut { throw WorkerDied() })
                Stop.BEFORE_COMMIT -> handler(provider, scenes = afterInsert { throw WorkerDied() })
            },
        )
        assertEquals(if (stop == Stop.BEFORE_SUBMIT) 0 else 1, provider.sent.size)
        assertEquals(if (stop >= Stop.BEFORE_COMMIT) 1 else 0, objects(VIDEO).size)
        if (stop == Stop.AFTER_COMMIT) assertOne(VIDEO) else assertNoRow(VIDEO)

        work.redispatch()
        assertEquals("SUCCEEDED", work.run(handler(provider)))
        assertEquals(1, provider.sent.size)
        assertEquals(15_000, assertOne(VIDEO)["duration_ms"])
    }

    /** 산 결과를 기억하지 못하는 다른 프로세스에서 다시 낸 경우다. 가짜 공급사의 기록은 프로세스와 함께 사라진다. */
    @ParameterizedTest
    @CsvSource("RESPONSE_LOST, $UNRESOLVED, 0", "BEFORE_FILE, SUCCEEDED, 1", "BEFORE_COMMIT, SUCCEEDED, 0", "AFTER_COMMIT, SUCCEEDED, 0")
    fun `another process buys again only when a person redispatched a settled request without a file`(
        stop: Stop, expected: String, bought: Int,
    ) {
        val first = Counting(if (stop == Stop.RESPONSE_LOST) Scenario.LOSE_RESPONSE else Scenario.SUCCEED)
        val work = Work(IMAGE)
        work.die(
            when (stop) {
                Stop.BEFORE_FILE -> handler(first, onPut { throw WorkerDied() })
                Stop.BEFORE_COMMIT -> handler(first, scenes = afterInsert { throw WorkerDied() })
                else -> handler(first)
            },
        )
        assertEquals(1, first.sent.size)
        work.redispatch()
        val next = Counting()
        assertEquals(expected to bought, work.run(handler(next)) to next.sent.size)
        if (stop == Stop.RESPONSE_LOST) assertNothingStored(IMAGE) else assertOne(IMAGE)
    }

    /** 저장소가 답하지 않은 것은 저장됐는지 모르는 것이다. 자동으로 다시 하면 한 번 더 살 수 있다. */
    @Test
    fun `a file whose storing is unknown waits for a person and is found then`() {
        val provider = Counting()
        val work = Work(IMAGE)
        val lost = object : ObjectStorage by storage {
            override fun putIfAbsent(key: FinalKey, body: InputStream, length: Long, mediaType: String, timeout: Duration): Boolean {
                storage.putIfAbsent(key, body, length, mediaType, timeout)
                throw StorageUnavailableException("응답 유실")
            }
        }
        assertEquals(UNRESOLVED, work.run(handler(provider, lost)))
        assertNoRow(IMAGE)
        work.redispatch()
        assertEquals("SUCCEEDED" to 1, work.run(handler(provider)) to provider.sent.size)
        assertOne(IMAGE)
    }

    @Test
    fun `a rolled back save is retried from the stored file and a lost commit answer is looked up`() {
        val provider = Counting()
        val work = Work(IMAGE)
        jdbc.whileFailing("INSERT", "scene_assets", "NEW.channel_id = '$channel'") {
            assertEquals("RETRY_WAIT/SCENE_NOT_SAVED", work.run(handler(provider)))
        }
        assertNoRow(IMAGE)
        work.redispatch()
        val committed = object : TransactionOperations {
            override fun <T> execute(action: TransactionCallback<T>): T {
                transactions.execute(action)
                error("커밋 응답 유실")
            }
        }
        assertEquals("SUCCEEDED" to 1, work.run(handler(provider, transactions = committed)) to provider.sent.size)
        assertOne(IMAGE)
    }

    /** ADR-088. 그림에서 한 번 쓰면 같은 장면의 영상에는 남지 않는다. 다른 장면은 따로 센다. */
    @Test
    fun `a request the provider failed is sent once more for each scene`() {
        val provider = Counting(failures = 1)
        val image = Work(IMAGE)
        assertEquals("RETRY_WAIT/SCENE_GENERATION_FAILED", image.run(handler(provider)))
        assertEquals(listOf(production.id to image.target.id), regenerated())
        assertNothingStored(IMAGE)
        image.redispatch()
        assertEquals("SUCCEEDED" to 2, image.run(handler(provider)) to provider.sent.size)
        assertEquals(listOf("SETTLED", "SETTLED"), account.states())
        assertOne(IMAGE)

        val failing = Counting(Scenario.FAIL)
        assertEquals("FAILED/SCENE_GENERATION_FAILED", Work(VIDEO).run(handler(failing)))
        assertEquals(1 to 1, failing.sent.size to regenerated().size)
        assertEquals("RETRY_WAIT/SCENE_GENERATION_FAILED", Work(IMAGE, scene = 1).run(handler(failing)))
        assertEquals(2, regenerated().size)
        // 새 제작은 앞 제작이 쓴 것을 세지 않는다
        production = reviewed.start()
        assertEquals("RETRY_WAIT/SCENE_GENERATION_FAILED", Work(IMAGE).run(handler(failing)))
    }

    /** 두 번째 실패 뒤에는 사람이 다시 낼 때마다 한 번씩만 보낸다. */
    @Test
    fun `a second failure waits for a person`() {
        val provider = Counting(failures = 3)
        val work = Work(IMAGE)
        val seen = List(4) { work.run(handler(provider)).also { if (it != "SUCCEEDED") work.redispatch() } }
        val failed = "SCENE_GENERATION_FAILED"
        assertEquals(listOf("RETRY_WAIT/$failed", "FAILED/$failed", "FAILED/$failed", "SUCCEEDED"), seen)
        assertEquals(4 to 1, provider.sent.size to regenerated().size)
        assertOne(IMAGE)
    }

    /** 기록만 남으면 다시 만들 기회를 잃고, 상태만 남으면 두 번 다시 만든다. */
    @Test
    fun `a regeneration is recorded only together with the retry it allows`() {
        val failing = Counting(Scenario.FAIL)
        val lost = Work(IMAGE)
        val running = lost.accept()
        val failure = assertThrows(RuntimeException::class.java) { handler(failing).run(running, Lease()) }
        jdbc.whileFailing("INSERT", "scene_regenerations", "NEW.job_id = '${lost.target.id}'") {
            assertThrows(Exception::class.java) { transactions.execute { completion.fail(running, failure) } }
        }
        assertEquals("RUNNING" to 0, lost.status() to regenerated().size)
        lost.takeAway()
        assertEquals(null to 0, transactions.execute { completion.fail(running, failure) } to regenerated().size)

        // 시도를 다 쓴 작업은 다시 보내지 않으므로 기회도 쓰지 않는다
        val last = Work(IMAGE, scene = 1)
        val broken = handler(failing, onOpen { throw StorageUnavailableException("끊김") })
        val seen = listOf(broken, broken, handler(failing)).map { last.run(it).also { last.redispatch() } }
        assertEquals(listOf("RETRY_WAIT/SCENE_UNAVAILABLE", "RETRY_WAIT/SCENE_UNAVAILABLE", "FAILED/SCENE_GENERATION_FAILED"), seen)
        assertEquals(0, regenerated().size)
    }

    enum class Block(val status: String, val requests: List<String>) {
        REJECTED("RETRY_WAIT/PROVIDER_REJECTED", listOf("RELEASED")),
        EXHAUSTED("FAILED/BUDGET_EXHAUSTED", emptyList()),
        PAUSED("RETRY_WAIT/PRODUCTION_PAUSED", emptyList()),
        LOST(UNRESOLVED, listOf("UNKNOWN")),

        /** 실패로 끝났지만 얼마를 썼는지 모른다. */
        USAGE_UNKNOWN(UNRESOLVED, listOf("UNKNOWN")),
    }

    /** 막은 것이 풀려도 결과를 모르는 요청은 다시 보내지 않는다. */
    @ParameterizedTest
    @EnumSource(Block::class)
    fun `only a settled failure uses up the regeneration`(block: Block) {
        val payer = if (block == Block.EXHAUSTED) TestAccount(jdbc, model = "fake").also { it.pool("0.5") } else account
        val work = Work(IMAGE, payer = payer)
        val provider = when (block) {
            Block.REJECTED -> Counting(Scenario.REJECT)
            Block.LOST -> Counting(Scenario.LOSE_REQUEST)
            Block.USAGE_UNKNOWN -> Counting(Scenario.FAIL, usageKnown = false)
            Block.EXHAUSTED, Block.PAUSED -> Counting()
        }
        // 시작한 뒤에 정지했다. 정지한 채로는 작업을 시작하지 않는다
        val pause = ProductionPause.Channel(channel)
        val stopping = onOpen { pauses.change(pause, block == Block.PAUSED) }
        assertEquals(block.status to block.requests, work.run(handler(provider, stopping)) to payer.states())
        assertEquals(0, regenerated().size)
        assertNothingStored(IMAGE)

        pauses.change(pause, false)
        work.redispatch()
        val next = Counting()
        val expected = if (block == Block.REJECTED || block == Block.PAUSED) "SUCCEEDED" else block.status
        assertEquals(expected, work.run(handler(next)))
        assertEquals(if (expected == "SUCCEEDED") 1 else 0, next.sent.size)
    }

    /** 앞 요청이 열린 채 다시 막혔다. RETRY_WAIT 나 FAILED 로 끝내면 사람이 대조할 기회가 없어진다. */
    @Test
    fun `a redispatched job never leaves an open request behind`() {
        val work = Work(IMAGE)
        assertEquals(UNRESOLVED, work.run(handler(Counting(Scenario.LOSE_RESPONSE))))
        work.redispatch()
        assertEquals(UNRESOLVED, work.run(handler(Counting(), onOpen { throw StorageUnavailableException("끊김") })))
        reviewed.start()
        work.redispatch()
        val next = Counting()
        assertEquals(UNRESOLVED to 0, work.run(handler(next)) to next.sent.size)
        assertEquals(listOf("UNKNOWN"), account.states())
    }

    /** 다시 만들기로 한 작업이 제작 정지에 막혀도 정지가 풀리면 한 번만 보낸다. */
    @Test
    fun `a pause after a failure neither uses up nor repeats the regeneration`() {
        val provider = Counting(failures = 1)
        val work = Work(IMAGE)
        val pause = ProductionPause.Channel(channel)
        val seen = listOf(false, true, false).map { paused ->
            pauses.change(pause, false)
            work.run(handler(provider, onOpen { pauses.change(pause, paused) })).also { if (it != "SUCCEEDED") work.redispatch() }
        }
        assertEquals(listOf("RETRY_WAIT/SCENE_GENERATION_FAILED", "RETRY_WAIT/PRODUCTION_PAUSED", "SUCCEEDED"), seen)
        assertEquals(2 to 1, provider.sent.size to regenerated().size)
    }

    enum class Change(val code: String, val apply: ReviewedProduction.() -> Unit) {
        VIDEO_REPLACED("PRODUCTION_SUPERSEDED", { link(scenes[0]) }),
        EVIDENCE_REJECTED("PRODUCTION_SUPERSEDED", { decideEvidence(ApprovalDecision.REJECT) }),
        PRODUCTION_STARTED("PRODUCTION_SUPERSEDED", { start() }),
        SCRIPT_REJECTED("APPROVAL_STALE", { script.decide(revision, ApprovalDecision.REJECT) }),
    }

    /** 처음 확인한 뒤 보내기 전에 바뀌었다. */
    @ParameterizedTest
    @EnumSource(Change::class)
    fun `a production that changed before the request sends nothing`(change: Change) {
        val provider = Counting()
        val work = Work(IMAGE)
        assertEquals("FAILED/${change.code}", work.run(handler(provider, onOpen { change.apply(reviewed) })))
        assertEquals(0 to emptyList<String>(), provider.sent.size to account.states())
        assertNothingStored(IMAGE)
    }

    /** 산 것은 앞 제작의 것으로 남는다. 새 제작은 쓰지 않고 새로 만든다. */
    @Test
    fun `a production that changed after the request keeps the result to itself`() {
        val provider = Counting()
        val old = production
        assertEquals("SUCCEEDED", Work(IMAGE).run(handler(provider, onPut { production = reviewed.start() })))
        assertEquals(1, jdbc.count("scene_assets WHERE production_id = ?", old.id))
        assertEquals("FAILED/SCENE_IMAGE_MISSING", Work(VIDEO).run(handler(provider)))
        assertEquals("SUCCEEDED", Work(IMAGE).run(handler(provider)))
        assertEquals(2 to 1, provider.sent.size to jdbc.count("scene_assets WHERE production_id = ?", production.id))
    }

    /** 실패한 작업을 다시 접수한 뒤, 사람이 앞의 작업을 재시도했다. */
    @Test
    fun `a retried job gives way to the next round`() {
        val first = Work(IMAGE)
        val provider = Counting()
        val second = Work(IMAGE, round = 2)
        assertEquals("FAILED/PRODUCTION_SUPERSEDED" to 0, first.run(handler(provider)) to provider.sent.size)
        assertEquals("SUCCEEDED", second.run(handler(provider)))
        first.redispatch()
        assertEquals("SUCCEEDED" to 1, first.run(handler(provider)) to provider.sent.size)
    }

    /** 접수는 콘텐츠를 잠근 채 이 작업의 행을 잠근다. 작업부터 잠그면 여기서 교착한다. */
    @Test
    fun `a new acceptance that locks the job does not deadlock`() {
        val work = Work(IMAGE)
        val provider = Counting()
        lateinit var run: CompletableFuture<String>
        transactions.executeWithoutResult {
            productions.lock(channel, reviewed.content)
            run = CompletableFuture.supplyAsync { work.run(handler(provider)) }
            val holder = DataSourceUtils.getConnection(dataSource)
            eventually { holder.blocksAnother() }
            checkNotNull(jobs.lock(work.target.id))
        }
        assertEquals("SUCCEEDED" to 1, run.get(20, TimeUnit.SECONDS) to provider.sent.size)
    }

    /** lease 를 회수한 뒤에도 앞 실행이 돌고 있다. 뒤 실행은 같은 요청을 이어 받고, 앞 실행은 행을 쓰지 못한다. */
    @Test
    fun `two workers on one job send one request and write one row`() {
        val work = Work(IMAGE)
        val provider = Counting()
        val asked = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val slow = object : ProviderPort by provider {
            override fun poll(ref: ProviderRequestRef): ProviderStatus {
                asked.countDown()
                check(resume.await(20, TimeUnit.SECONDS))
                return provider.poll(ref)
            }
        }
        val running = work.accept()
        val first = CompletableFuture.supplyAsync { runCatching { handler(slow).run(running, Lease()) }.exceptionOrNull() }
        check(asked.await(20, TimeUnit.SECONDS))
        work.takeAway()
        work.redispatch()
        assertEquals("SUCCEEDED", work.run(handler(provider)))
        resume.countDown()
        assertEquals(SceneLeaseLostException::class, first.get(20, TimeUnit.SECONDS)?.let { it::class })
        assertEquals(1 to listOf("SETTLED"), provider.sent.size to account.states())
        assertOne(IMAGE)
    }

    enum class Lost { FLAG, DATABASE, INTERRUPT }

    @ParameterizedTest
    @EnumSource(Lost::class)
    fun `a lost lease sends nothing`(lost: Lost) {
        val provider = Counting()
        val work = Work(IMAGE)
        val running = work.accept()
        val lease = Lease()
        if (lost == Lost.FLAG) lease.lost = true
        if (lost == Lost.DATABASE) work.takeAway()
        // 종료할 때는 lease 가 남은 채 interrupt 만 걸린다. 저장소를 읽은 뒤에 걸려도 보내지 않는다
        val storage = onOpen(after = { if (lost == Lost.INTERRUPT) Thread.currentThread().interrupt() }) {}
        assertThrows(SceneLeaseLostException::class.java) { handler(provider, storage).run(running, lease) }
        assertEquals(lost == Lost.INTERRUPT, Thread.interrupted())
        assertEquals(0 to emptyList<String>(), provider.sent.size to account.states())
        assertNothingStored(IMAGE)
    }

    /** 이미 산 그림의 파일은 남겨 다음 실행이 쓴다. 행은 lease 를 가진 실행만 쓴다. */
    @Test
    fun `a lease lost after buying keeps the file and writes no row`() {
        val provider = Counting()
        val work = Work(IMAGE)
        val running = work.accept()
        assertThrows(SceneLeaseLostException::class.java) { handler(provider, onPut { work.takeAway() }).run(running, Lease()) }
        assertEquals(1, objects(IMAGE).size)
        assertNoRow(IMAGE)
        work.redispatch()
        assertEquals("SUCCEEDED" to 1, work.run(handler(provider)) to provider.sent.size)
        assertOne(IMAGE)
    }

    /** 배포로 종료 유예가 지나 저장이 끊겼다. 산 것을 버리면 다시 냈을 때 한 번 더 산다. */
    @Test
    fun `an interrupt while storing keeps what was bought`() {
        val provider = Counting()
        val work = Work(IMAGE)
        val running = work.accept()
        var cut = false
        val storage = onPut {
            if (!cut) {
                cut = true
                Thread.currentThread().interrupt()
                throw StorageUnavailableException("저장이 끊겼습니다")
            }
        }
        assertThrows(SceneLeaseLostException::class.java) { handler(provider, storage).run(running, Lease()) }
        assertTrue(Thread.interrupted())
        assertEquals(1, objects(IMAGE).size)
        assertNoRow(IMAGE)
        work.takeAway()
        work.redispatch()
        assertEquals("SUCCEEDED" to 1, work.run(handler(provider)) to provider.sent.size)
        assertOne(IMAGE)
    }

    /** 쓸 수 있는 결과인데 얼마를 썼는지 모르고 저장까지 실패했다. */
    @Test
    fun `a usable result with unknown usage is not bought again after a failed save`() {
        val provider = Counting(usageKnown = false)
        val work = Work(IMAGE)
        val failing = object : SceneAssetStore by scenes {
            override fun insert(production: Production, job: SceneAssetJob, width: Int, height: Int): Unit = error("DB 장애")
        }
        assertEquals("RETRY_WAIT/SCENE_NOT_SAVED", work.run(handler(provider, scenes = failing)))
        work.redispatch()
        assertEquals("SUCCEEDED" to 1, work.run(handler(provider)) to provider.sent.size)
        assertOne(IMAGE)
    }

    @Test
    fun `an accepted request is asked again until it ends`() {
        val provider = Counting()
        val slow = object : ProviderPort by provider {
            private var asked = 0
            override fun poll(ref: ProviderRequestRef) = if (++asked < 4) ProviderStatus.ACCEPTED else provider.poll(ref)
        }
        assertEquals("SUCCEEDED", Work(IMAGE).run(handler(slow)))

        // 끝나지 않으면 다시 보내지 않고 사람을 기다린다. 다시 내도 같은 요청을 묻는다
        val stuck = Counting(Scenario.STAY_ACCEPTED)
        val work = Work(IMAGE, scene = 1)
        assertEquals(UNRESOLVED, work.run(handler(stuck)))
        work.redispatch()
        assertEquals(UNRESOLVED, work.run(handler(stuck)))
        assertEquals(1 to 0, stuck.sent.size to regenerated().size)
    }

    /** 저장소에 닿지 못하면 사지 않는다. 산 뒤에 저장하지 못하는 일을 줄인다. */
    @Test
    fun `an unavailable storage is retried before anything is bought`() {
        val provider = Counting()
        val work = Work(IMAGE)
        assertEquals("RETRY_WAIT/SCENE_UNAVAILABLE", work.run(handler(provider, onOpen { throw StorageUnavailableException("끊김") })))
        assertEquals(0 to emptyList<String>(), provider.sent.size to account.states())
        work.redispatch()
        assertEquals("SUCCEEDED", work.run(handler(provider)))
    }

    /** 접수가 먼저 막지만 여기서도 본다. */
    @Test
    fun `a scene without its prompt or picture sends nothing`() {
        val draft = scenePromptDraft().withScene(0) { copy(videoPrompt = null) }.withScene(1) { copy(imagePrompt = null) }
        reviewed = ReviewedProduction(beans, actor, channel, draft)
        production = reviewed.start()
        val provider = Counting()
        assertEquals("FAILED/SCENE_PROMPT_MISSING", Work(VIDEO).run(handler(provider)))
        assertEquals("FAILED/SCENE_PROMPT_MISSING", Work(IMAGE, scene = 1).run(handler(provider)))
        assertEquals("FAILED/SCENE_IMAGE_MISSING", Work(VIDEO, scene = 1).run(handler(provider)))
        assertEquals(0 to emptyList<String>(), provider.sent.size to account.states())
    }

    /** 행은 있는데 저장소에 파일이 없다. */
    @Test
    fun `a clip is not made from a picture that is gone`() {
        val provider = Counting()
        assertEquals("SUCCEEDED", Work(IMAGE).run(handler(provider)))
        val gone = object : ObjectStorage by storage {
            override fun open(key: ObjectKey, range: ByteRange?): InputStream = throw ObjectMissingException(key)
        }
        assertEquals("FAILED/SCENE_IMAGE_MISSING" to 1, Work(VIDEO).run(handler(provider, gone)) to provider.sent.size)
    }

    /** 실제 공급사는 연결하지 않는다. */
    @Test
    fun `only a mock provider that takes the input is asked`() {
        open class Other : ProviderPort by FakeProvider() {
            override fun submit(prepared: PreparedRequest): Submission = error("받지 않는 공급사를 불렀다")
        }
        val real = object : Other() {
            override fun prepare(request: ProviderRequest) = FakeProvider().prepare(request).copy(sourceMode = SourceMode.OFFICIAL_API)
        }
        val silent = object : Other() {
            override fun capabilities() = setOf(Capability.SPEECH)
        }
        val refusing = object : Other() {
            override fun prepare(request: ProviderRequest): PreparedRequest = throw IllegalArgumentException("너무 긴 장면")
        }
        listOf(real, silent, refusing).forEachIndexed { index, other ->
            assertEquals("FAILED/SCENE_PROVIDER_MISMATCH", Work(IMAGE, round = index + 1).run(handler(other)))
        }
        assertEquals(emptyList<String>(), account.states())
    }

    enum class Bad(val step: SceneStep, val made: (Artifact) -> Artifact) {
        NOT_PNG(IMAGE, { Artifact("image/png", "OggS".toByteArray()) }),
        OTHER_TYPE(IMAGE, { Artifact("image/webp", it.bytes) }),
        NOT_MP4(VIDEO, { Artifact("video/mp4", "OggS".toByteArray(), it.durationMs) }),
        // 공급사가 답한 길이는 충분해도 파일을 믿는다
        NO_LENGTH(VIDEO, { Artifact("video/mp4", clip(0), it.durationMs) }),
        TOO_SHORT(VIDEO, { Artifact("video/mp4", clip(SCENE_MS - 1), it.durationMs) }),
    }

    /** 값은 치렀지만 쓸 수 없다. 같은 요청을 스스로 다시 보내지 않는다. */
    @ParameterizedTest
    @EnumSource(Bad::class)
    fun `a result that cannot be used stops without buying again`(bad: Bad) {
        if (bad.step == VIDEO) assertEquals("SUCCEEDED", Work(IMAGE).run(handler(Counting())))
        val provider = Counting(made = bad.made)
        assertEquals("FAILED/SCENE_RESULT_UNUSABLE", Work(bad.step).run(handler(provider)))
        assertEquals(1 to 0, provider.sent.size to regenerated().size)
        assertNothingStored(bad.step)
        // 얼마를 썼는지 모르면 요청이 열려 있어 끝내지 않는다
        val unknown = Counting(made = bad.made, usageKnown = false)
        assertEquals(UNRESOLVED, Work(bad.step, round = 2).run(handler(unknown)))
    }

    @Test
    fun `a clip as long as its scene is used and its length is read from the file`() {
        assertEquals("SUCCEEDED", Work(IMAGE).run(handler(Counting())))
        assertEquals("SUCCEEDED", Work(VIDEO).run(handler(Counting(made = { Artifact(it.mediaType, clip(SCENE_MS), it.durationMs) }))))
        assertEquals(SCENE_MS, assertOne(VIDEO)["duration_ms"])
    }

    /** 사람이 확인해야 할 파일이다. 새로 사도 그 자리에 저장할 수 없다. */
    @ParameterizedTest
    @ValueSource(strings = ["NOT_MP4", "SHORT", "NO_LENGTH"])
    fun `an unusable file in the place of a clip is neither used nor bought again`(content: String) {
        assertEquals("SUCCEEDED", Work(IMAGE).run(handler(Counting())))
        val file = when (content) {
            "SHORT" -> clip(SCENE_MS - 1)
            "NO_LENGTH" -> clip(0)
            else -> "OggS".toByteArray()
        }
        val work = Work(VIDEO)
        val key = FinalKey(channel, work.target.assetId, "mp4")
        storage.putIfAbsent(key, file.inputStream(), file.size.toLong(), "video/mp4", Duration.ofSeconds(10))
        val provider = Counting()
        assertEquals("FAILED/SCENE_FILE_UNREADABLE" to 0, work.run(handler(provider)) to provider.sent.size)
        assertNoRow(VIDEO)
    }

    @Test
    fun `an input that does not name a scene of this production is refused`() {
        val target = Work(IMAGE).target
        val foreign = ReviewedProduction(beans, actor, addChannel(), scenePromptDraft()).start()
        val sibling = ReviewedProduction(beans, actor, channel, scenePromptDraft()).scenes[0]
        val provider = Counting()
        fun run(id: UUID, input: Map<String, String>): String {
            val job = AcceptedJob(id, channel, JobType.SCENE_ASSET, 1, 1, 3, UUID.randomUUID(), "trace", input, UUID.randomUUID())
            return assertThrows(PermanentJobException::class.java) { handler(provider).run(job, Lease()) }.errorCode
        }
        val seen = listOf(
            run(target.id, target.toInput() + ("sceneId" to "1-1-1-1-1")),
            // 작업 ID 가 입력에서 나온 것이 아니면 다음 차례를 찾지 못한다
            run(UUID.randomUUID(), target.toInput()),
            target.copy(productionId = foreign.id).let { run(it.id, it.toInput()) },
            target.copy(sceneId = sibling).let { run(it.id, it.toInput()) },
        )
        assertEquals(List(4) { "SCENE_INPUT_INVALID" } to 0, seen to provider.sent.size)
    }

    private fun addChannel() = jdbc.addChannel().also { jdbc.addMember(it, owner, "OWNER") }

    /** 장면 하나를 만드는 작업. 작업 실행기처럼 수락하고 끝을 적는다. */
    private inner class Work(step: SceneStep, scene: Int = 0, round: Int = 1, payer: TestAccount = account) {
        val target = SceneAssetJob(production.id, reviewed.scenes[scene], step, round, payer.id, SCENE_MS)
        private var generation = 1

        init {
            val revision = reviewed.run { JobRevision(content, revision.id, revision.revisionNo, scriptApproval) }
            transactions.execute {
                intake.enqueue(actor.userId, NewJob(target.id, channel, JobType.SCENE_ASSET, target.toInput(), "trace", revision))
            }
        }

        fun accept(): AcceptedJob =
            locked { jobs.startAttempt(target.id, generation, "test-worker", Duration.ofSeconds(60), UUID.randomUUID()) }

        /** `상태/오류`. 성공하면 상태만 돌려준다. */
        fun run(handler: SceneAssetHandler): String {
            val running = accept()
            val failure = runCatching { handler.run(running, Lease()) }.exceptionOrNull()
            transactions.executeWithoutResult {
                if (failure == null) completion.succeed(running) else completion.fail(running, failure)
            }
            return status()
        }

        fun status(): String = jdbc.sql("SELECT concat_ws('/', status, last_error_code) FROM jobs WHERE id = ?").param(target.id)
            .query(String::class.java).single()

        /** 끝을 적지 못하고 죽었다. lease 가 끝나면 복구가 [takeAway] 처럼 바꾼다(P1-17). */
        fun die(handler: SceneAssetHandler) {
            val running = accept()
            runCatching { handler.run(running, Lease()) }
            takeAway()
        }

        fun takeAway() {
            locked { jobs.stop(target.id, JobStatus.RUNNING, JobStatus.NEEDS_RECONCILIATION, "LEASE_EXPIRED") }
        }

        /** RETRY_WAIT 면 복구가, 그 밖에는 OWNER 가 낸다. */
        fun redispatch() {
            generation = locked { jobs.redispatch(target.id) }.dispatchGeneration
        }

        private fun <T : Any> locked(change: () -> T): T = checkNotNull(
            transactions.execute {
                jobs.lock(target.id)
                change()
            },
        )
    }

    /** 받은 요청을 순서대로 남기는 가짜 공급사. 처음 [failures] 개는 접수한 뒤 실패로 끝낸다. [made] 는 결과를 바꾼다. */
    private class Counting(
        scenario: Scenario = Scenario.SUCCEED, private val failures: Int = 0, private val usageKnown: Boolean = true,
        private val made: (Artifact) -> Artifact = { it }, private val real: FakeProvider = FakeProvider(scenario),
    ) : ProviderPort by real {
        private val failing = FakeProvider(Scenario.FAIL)
        private val failed = ConcurrentHashMap.newKeySet<ProviderRequestRef>()
        val sent = CopyOnWriteArrayList<ProviderInput>()

        override fun submit(prepared: PreparedRequest): Submission {
            sent += prepared.request.input
            return if (sent.size > failures) real.submit(prepared) else failing.submit(prepared).also { failed += it.ref }
        }

        override fun poll(ref: ProviderRequestRef) = if (ref in failed) failing.poll(ref) else real.poll(ref)

        override fun collect(ref: ProviderRequestRef) = (if (ref in failed) failing else real).collect(ref).let { result ->
            ProviderResult(
                result.artifacts.map(made),
                if (usageKnown) result.receipt else result.receipt.copy(actual = null, outcome = UsageOutcome.UNKNOWN),
            )
        }
    }

    private val clock = Clock.fixed(BUDGET_NOW, ZoneOffset.UTC)

    private fun handler(
        provider: ProviderPort,
        storage: ObjectStorage = this.storage,
        scenes: SceneAssetStore = this.scenes,
        transactions: TransactionOperations = this.transactions,
    ) = SceneAssetHandler(
        productions, scenes, GeneratedAssets(assets, storage), provider, ProviderCalls(ledger, provider, gate, clock),
        jobs, completion, transactions, pollInterval = Duration.ofMillis(10), maxWait = Duration.ofMillis(300),
    )

    private fun onOpen(after: () -> Unit = {}, before: () -> Unit) = object : ObjectStorage by storage {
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

    private fun afterInsert(after: () -> Unit) = object : SceneAssetStore by scenes {
        override fun insert(production: Production, job: SceneAssetJob, width: Int, height: Int) {
            scenes.insert(production, job, width, height)
            after()
        }
    }

    private fun regenerated(): List<Pair<UUID, UUID>> =
        jdbc.sql("SELECT production_id, job_id FROM scene_regenerations WHERE channel_id = ? ORDER BY created_at").param(channel)
            .query { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getObject(2, UUID::class.java) }.list()

    private fun assetId(step: SceneStep) = SceneAssetJob(production.id, reviewed.scenes[0], step, 1, account.id, SCENE_MS).assetId

    private fun objects(step: SceneStep) = TestMinio.objects("channels/$channel/assets/${assetId(step)}/")

    private fun bytes(step: SceneStep): ByteArray =
        storage.open(FinalKey(channel, assetId(step), step.format.extension)).use { it.readAllBytes() }

    private fun saved(step: SceneStep): Map<String, Any?> = jdbc.sql(
        """
        SELECT s.asset_id, s.width, s.height, a.media_type, a.duration_ms, a.source_mode, a.rights_status, a.status, a.size_bytes
        FROM scene_assets s JOIN assets a ON a.id = s.asset_id WHERE s.production_id = ? AND s.scene_id = ? AND s.step = ?
        """,
    ).params(production.id, reviewed.scenes[0], step.name).query().singleRow()

    /** 첫 장면의 결과가 하나뿐이고 행이 실제 object 와 맞는다. */
    private fun assertOne(step: SceneStep): Map<String, Any?> {
        val row = saved(step)
        assertEquals(assetId(step) to bytes(step).size.toLong(), row["asset_id"] to row["size_bytes"])
        assertEquals(1, objects(step).size)
        return row
    }

    private fun assertNoRow(step: SceneStep) = assertEquals(
        0 to 0,
        jdbc.count("scene_assets WHERE production_id = ? AND step = ?", production.id, step.name) to
            jdbc.count("assets WHERE id = ?", assetId(step)),
    )

    private fun assertNothingStored(step: SceneStep) {
        assertNoRow(step)
        assertEquals(0, objects(step).size)
    }
}
