package foundry.domainlayer.render.application.service

import foundry.domainlayer.asset.application.port.out.AssetReferenceKind
import foundry.domainlayer.asset.application.port.out.AssetStore
import foundry.domainlayer.asset.application.service.AssetRetentionCheck
import foundry.domainlayer.asset.application.service.GeneratedAssets
import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ProductionSettingsService
import foundry.domainlayer.content.application.service.ContentService
import foundry.domainlayer.content.application.service.RenderingContent
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.ContentState
import foundry.domainlayer.job.application.port.out.JobStore
import foundry.domainlayer.job.application.port.out.Lease
import foundry.domainlayer.job.application.port.out.OutboxStore
import foundry.domainlayer.job.application.service.JobCompletion
import foundry.domainlayer.job.application.service.JobIntake
import foundry.domainlayer.job.domain.model.AcceptedJob
import foundry.domainlayer.job.domain.model.JobRevision
import foundry.domainlayer.job.domain.model.JobType
import foundry.domainlayer.job.domain.model.NewJob
import foundry.domainlayer.job.domain.model.PermanentJobException
import foundry.domainlayer.job.domain.model.RetryableJobException
import foundry.domainlayer.production.application.service.Productions
import foundry.domainlayer.production.domain.model.Production
import foundry.domainlayer.production.domain.model.RenderJob
import foundry.domainlayer.render.adapter.out.remotion.RemotionEngine
import foundry.domainlayer.render.application.port.out.RenderEngine
import foundry.domainlayer.render.application.port.out.RenderInputReader
import foundry.domainlayer.render.application.port.out.RenderStore
import foundry.domainlayer.render.application.port.out.RenderWorkspace
import foundry.domainlayer.render.domain.model.RejectedStage
import foundry.domainlayer.render.domain.model.RenderProblem
import foundry.domainlayer.render.domain.model.RenderProblemCode
import foundry.domainlayer.render.domain.model.RenderRejectedException
import foundry.domainlayer.render.domain.model.RenderedVideo
import foundry.domainlayer.storage.application.port.out.ObjectStorage
import foundry.domainlayer.storage.domain.model.FinalKey
import foundry.support.Contracts
import foundry.support.FakeRenderer
import foundry.support.ReviewedProduction
import foundry.support.StorageApiTest
import foundry.support.addChannel
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.blocksAnother
import foundry.support.count
import foundry.support.eventually
import foundry.support.sampleDraft
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DataSourceUtils
import org.springframework.transaction.support.TransactionCallback
import org.springframework.transaction.support.TransactionOperations
import org.springframework.transaction.support.TransactionTemplate
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/** P3-44: 접수한 제작 하나가 어디에서 멈추거나 무엇이 바뀌어도 완성본은 하나이고, 확인한 것과 다른 완성본은 남지 않는다. */
@StorageApiTest
class FinalRenderHandlerTest @Autowired constructor(
    private val jdbc: JdbcClient,
    private val beans: BeanFactory,
    private val transactions: TransactionTemplate,
    private val productions: Productions,
    private val timelines: ProductionTimelines,
    private val contents: RenderingContent,
    private val renders: RenderStore,
    private val inputs: RenderInputReader,
    private val assets: AssetStore,
    private val storage: ObjectStorage,
    private val intake: JobIntake,
    private val jobs: JobStore,
    private val retention: AssetRetentionCheck,
    private val editing: ContentService,
    private val settings: ProductionSettingsService,
    private val dataSource: DataSource,
    outbox: OutboxStore,
    passwords: PasswordHasher,
) {
    /** 렌더하는 동안 생기는 변화와 작업에 남는 이유. */
    enum class Change(val code: String, val apply: FinalRenderHandlerTest.() -> Unit) {
        VIDEO_REPLACED("PRODUCTION_SUPERSEDED", { reviewed.link(reviewed.scenes[0]) }),
        EVIDENCE_REJECTED("PRODUCTION_SUPERSEDED", { reviewed.decideEvidence(ApprovalDecision.REJECT) }),
        PRODUCTION_STARTED("PRODUCTION_SUPERSEDED", { reviewed.start() }),
        // 영상을 바꿨다가 되돌리면 승인은 다시 맞지만 콘텐츠는 앞 단계로 돌아가 있다
        CONTENT_RETURNED("PRODUCTION_SUPERSEDED", { move(ContentState.ASSETS_PENDING) }),
        SCRIPT_EDITED("APPROVAL_STALE", {
            // 합성이 콘텐츠의 버전을 올렸으므로 화면이 읽는 것처럼 지금 버전을 읽는다
            val version = jdbc.sql("SELECT version FROM contents WHERE id = ?").param(reviewed.content).query(Int::class.java).single()
            transactions.executeWithoutResult {
                editing.addRevision(channel, reviewed.content, version, sampleDraft.copy(title = "고친 제목"), actor.userId, "trace")
            }
        }),
    }

    @TempDir
    lateinit var root: Path

    private val owner = jdbc.addUser(passwords)
    private val actor = Actor(owner.id, owner.loginId, admin = false)
    private val admin = actor.copy(admin = true)
    private val channel = addChannel()
    private val completion = JobCompletion(jobs, outbox, Duration.ofSeconds(60))
    private lateinit var reviewed: ReviewedProduction
    private lateinit var production: Production

    /** 렌더하러 들어온 횟수. */
    private var rendered = 0
    private var rounds = 0

    /** 렌더 실행기가 받은 타임라인. */
    private val timelineJsons = mutableListOf<String>()

    @BeforeEach
    fun accept() {
        reviewed = ReviewedProduction(beans, actor, channel)
        reviewed.clips.forEach(::upload)
        production = reviewed.start()
        move(ContentState.RENDER_READY)
    }

    @Test
    fun `an accepted production becomes one checked video that waits for review`() {
        val job = accepted()
        run(job)
        assertEquals(ContentState.REVIEW_REQUIRED, state())
        val render = jdbc.sql("SELECT * FROM renders WHERE production_id = ?").param(production.id).query().singleRow()
        assertEquals(job.id, render["job_id"])
        val asset = jdbc.sql("SELECT * FROM assets WHERE id = ?").param(render["asset_id"]).query().singleRow()
        assertEquals(
            listOf("READY", "video/mp4", "LOCAL", "REVIEW_REQUIRED"),
            listOf("status", "media_type", "source_mode", "rights_status").map(asset::get),
        )
        assertEquals(2, jdbc.count("renders r, jsonb_array_elements(r.check_record -> 'inputs') WHERE r.production_id = ?", production.id))
        val video = storage.open(FinalKey(channel, render["asset_id"] as UUID, "mp4")).use { it.readAllBytes() }
        assertEquals(asset["size_bytes"], video.size.toLong())
        assertEquals(true, transactions.execute { completion.succeed(job) })
    }

    /** 승인한 뒤 채널의 자막 모양을 바꿔도 이 제작은 승인한 모양으로 끝난다. 새 모양은 대본을 다시 승인한 제작부터 쓴다. */
    @Test
    fun `the caption style comes from the approval and not from the settings of now`() {
        val approved = settings.get(actor, channel)
        val changed = approved.values.copy(captionPresetId = "test-outline")
        assertNotEquals(changed, approved.values)
        settings.save(admin, channel, approved.version, changed, "trace")
        run(accepted())
        assertEquals(ContentState.REVIEW_REQUIRED, state())

        accept()
        run(accepted())
        assertEquals(listOf(approved.values, changed).map { it.captionPresetId }, timelineJsons.map(::captionPreset))
    }

    /** 파일은 저장했지만 행을 적지 못하고 죽었다. 다시 실행한 작업이 그 파일을 쓴다. */
    @Test
    fun `a restart after the file was stored does not encode again`() {
        val broken = object : RenderStore by renders {
            override fun insert(production: Production, jobId: UUID, assetId: UUID, timelineSha256: String, recordJson: String) =
                error("커밋하기 전에 연결이 끊겼다")
        }
        val job = accepted()
        val failure = assertThrows(RetryableJobException::class.java) { handler(renders = broken).run(job, Lease()) }
        assertEquals("RENDER_NOT_SAVED", failure.errorCode)
        assertNothingSaved()
        assertEquals(ContentState.RENDERING, state())

        run(restarted(job))
        assertEquals(ContentState.REVIEW_REQUIRED, state())
        assertEquals(1, jdbc.count("renders WHERE production_id = ? AND check_record -> 'encoded' = 'false'", production.id))
        assertEquals(1, jdbc.count("assets WHERE channel_id = ? AND source_mode = 'LOCAL'", channel))
    }

    /** 커밋한 뒤 작업을 끝내기 전에 죽었다. 그 사이 승인이 바뀌어도 만든 완성본은 그대로 남는다. */
    @Test
    fun `a restart after the video was recorded only finishes the job`() {
        val job = accepted()
        run(job)
        reviewed.link(reviewed.scenes[0])
        run(restarted(job))
        assertEquals(1, rendered)
        assertEquals(1, jdbc.count("renders WHERE production_id = ?", production.id))
    }

    /** 커밋됐지만 응답을 잃은 것은 실패가 아니다. */
    @Test
    fun `a lost answer to the commit is not a failure`() {
        val lost = object : TransactionOperations {
            override fun <T> execute(action: TransactionCallback<T>): T {
                val result = transactions.execute(action)
                if (rendered > 0) error("커밋 응답 유실")
                @Suppress("UNCHECKED_CAST")
                return result as T
            }
        }
        handler(transactions = lost).run(accepted(), Lease())
        assertEquals(1 to ContentState.REVIEW_REQUIRED, rendered to state())
        assertEquals(1, jdbc.count("renders WHERE production_id = ?", production.id))
    }

    @ParameterizedTest
    @EnumSource(Change::class)
    fun `a change while rendering leaves no video`(change: Change) {
        val job = accepted()
        assertStops(change.code, job) { change.apply(this) }
        assertEquals(1, rendered)
        assertNothingSaved()
        assertNotEquals(ContentState.REVIEW_REQUIRED, state())
    }

    @ParameterizedTest
    @EnumSource(Change::class)
    fun `a change before the start renders nothing`(change: Change) {
        val job = accepted()
        change.apply(this)
        val before = state()
        assertStops(change.code, job)
        assertEquals(0 to before, rendered to state())
        assertNothingSaved()
    }

    /** 새 접수는 콘텐츠를 잠근 채 이 작업을 취소한다. 작업부터 잠그면 여기서 교착한다. */
    @Test
    fun `a new acceptance that cancels the job wins without a deadlock`() {
        val job = accepted()
        lateinit var run: CompletableFuture<Void>
        transactions.executeWithoutResult {
            productions.lock(channel, reviewed.content)
            run = CompletableFuture.runAsync { run(job) }
            val holder = DataSourceUtils.getConnection(dataSource)
            eventually { holder.blocksAnother() }
            assertEquals(1, intake.cancelUnfinished(actor.userId, channel, listOf(job.id), "trace").size)
        }
        run.get(20, TimeUnit.SECONDS)
        assertEquals(0 to ContentState.RENDER_READY, rendered to state())
        assertNothingSaved()
    }

    /** 취소한 작업은 콘텐츠를 `RENDERING` 에 두고 떠난다. 같은 제작의 다음 작업이 거기서 이어 간다. */
    @Test
    fun `a job cancelled while rendering saves nothing and the next one finishes`() {
        val job = accepted()
        run(job) { transactions.execute { intake.cancelUnfinished(actor.userId, channel, listOf(job.id), "trace") } }
        assertEquals(1, rendered)
        assertNothingSaved()
        assertEquals(ContentState.RENDERING, state())
        run(accepted())
        assertEquals(ContentState.REVIEW_REQUIRED, state())
        assertEquals(1, jdbc.count("renders WHERE production_id = ?", production.id))
    }

    @Test
    fun `a lost lease saves nothing`() {
        val lease = Lease()
        handler { lease.lost = true }.run(accepted(), lease)
        assertEquals(1, rendered)
        assertNothingSaved()
    }

    @Test
    fun `a video the renderer rejects is not retried`() {
        assertStops("RENDER_CHECK_FAILED", accepted()) {
            throw RenderRejectedException(RejectedStage.CHECK, "소리가 없습니다", listOf(RenderProblem(RenderProblemCode.VIDEO_SILENT)))
        }
        assertNothingSaved()
    }

    @Test
    fun `a production of another channel is not rendered`() {
        assertStops("RENDER_PRODUCTION_INVALID", accepted(RenderJob(ReviewedProduction(beans, actor, addChannel()).start().id, 1).toInput()))
        assertEquals(0, rendered)
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "x", "1-1-1-1-1"])
    fun `an input without a production is not retried`(id: String) {
        assertStops("RENDER_PRODUCTION_INVALID", accepted(mapOf("productionId" to id, "round" to "1")))
        assertStops("RENDER_PRODUCTION_INVALID", accepted(RenderJob(UUID.randomUUID(), 1).toInput()))
        assertStops("RENDER_PRODUCTION_INVALID", accepted(mapOf("productionId" to "${production.id}", "round" to id)))
        assertEquals(0, rendered)
    }

    /** 실패한 작업을 다시 접수한 뒤, 사람이 앞의 작업을 재시도했다. */
    @Test
    fun `a retried job gives way to the next one`() {
        val first = accepted()
        val second = accepted()
        assertStops("PRODUCTION_SUPERSEDED", first)
        assertEquals(0 to ContentState.RENDER_READY, rendered to state())
        run(second)
        run(first)
        assertEquals(1 to ContentState.REVIEW_REQUIRED, rendered to state())
    }

    /** 접수가 먼저 막지만, 재료의 규칙이 바뀐 뒤에 실행될 수 있다. */
    @Test
    fun `scenes that cannot be composed are not retried`() {
        reviewed.link(reviewed.scenes[1], voiceChecked = false)
        production = reviewed.start()
        assertStops("TIMELINE_REJECTED", accepted())
        assertEquals(0 to ContentState.RENDER_READY, rendered to state())
    }

    /** V38 의 삭제가 쓰는 확인이다. 완성본과, 완성본에 들어간 영상은 연결을 풀어도 지울 수 없다. */
    @Test
    fun `the videos of a production cannot be deleted`() {
        val job = accepted()
        val used = reviewed.clips.first()
        assertEquals(true, AssetReferenceKind.ACTIVE_RENDER in references(used))
        run(job)
        assertEquals(true, transactions.execute { completion.succeed(job) })
        reviewed.link(reviewed.scenes[0])
        assertEquals(true, AssetReferenceKind.RENDER_INPUT_UNVERIFIED in references(used))
        val output = jdbc.sql("SELECT asset_id FROM renders WHERE production_id = ?").param(production.id).query(UUID::class.java).single()
        assertEquals(true, AssetReferenceKind.RENDER_OUTPUT in references(output))
    }

    private fun addChannel() = jdbc.addChannel().also { jdbc.addMember(it, owner, "OWNER") }

    private fun references(asset: UUID) = checkNotNull(transactions.execute { retention.recheck(actor, channel, asset) })
        .also { assertEquals(false, it.eligibleForDeletion) }.references.map { it.kind }

    private fun handler(
        renders: RenderStore = this.renders, transactions: TransactionOperations = this.transactions, during: () -> Unit = {},
    ): FinalRenderHandler {
        val remotion = RemotionEngine(FakeRenderer.settings(root), pollInterval = Duration.ofMillis(50))
        val engine = object : RenderEngine {
            override fun <T> use(inputBytes: Long, work: (RenderWorkspace) -> T): T {
                rendered++
                during()
                return remotion.use(inputBytes) { workspace ->
                    work(object : RenderWorkspace by workspace {
                        override fun render(timelineJson: String, soundPlanJson: String?): RenderedVideo {
                            timelineJsons += timelineJson
                            return workspace.render(timelineJson, soundPlanJson)
                        }
                    })
                }
            }
        }
        val videos = VideoRenders(inputs, engine, storage, GeneratedAssets(assets, storage))
        return FinalRenderHandler(productions, timelines, videos, renders, contents, jobs, completion, transactions)
    }

    private fun captionPreset(timelineJson: String) = Contracts.json.readTree(timelineJson)["captionPresetId"].asString()

    private fun run(job: AcceptedJob, during: () -> Unit = {}) = handler(during = during).run(job, Lease())

    private fun assertStops(code: String, job: AcceptedJob, during: () -> Unit = {}) =
        assertEquals(code, assertThrows(PermanentJobException::class.java) { run(job, during) }.errorCode)

    /** 접수하고 worker 가 수락한 이 제작의 다음 작업. */
    private fun accepted(): AcceptedJob = RenderJob(production.id, ++rounds).let { accepted(it.toInput(), it.id) }

    private fun accepted(input: Map<String, String>, id: UUID = UUID.randomUUID()): AcceptedJob = checkNotNull(
        transactions.execute {
            val new = NewJob(
                id, channel, JobType.RENDER_FINAL, input,
                "trace", JobRevision(reviewed.content, reviewed.revision.id, reviewed.revision.revisionNo, reviewed.scriptApproval),
            )
            start(intake.enqueue(actor.userId, new).id, generation = 1)
        },
    )

    /** worker 가 죽어 lease 를 회수한 뒤 다시 수락한 작업. */
    private fun restarted(job: AcceptedJob): AcceptedJob = checkNotNull(
        transactions.execute {
            jdbc.sql("UPDATE jobs SET lease_until = now() - interval '1 second' WHERE id = ?").param(job.id).update()
            // 다른 시험이 남긴 만료된 작업도 함께 회수한다
            assertEquals(1, jobs.reclaimExpired(emptySet(), 1000).count { it.id == job.id })
            start(job.id, job.generation + 1)
        },
    )

    private fun start(job: UUID, generation: Int) =
        jobs.startAttempt(job, generation, "worker", Duration.ofSeconds(60), UUID.randomUUID())

    private fun upload(asset: UUID) = ReviewedProduction.CLIP.let {
        storage.putIfAbsent(FinalKey(channel, asset, "mp4"), it.inputStream(), it.size.toLong(), "video/mp4", Duration.ofSeconds(10))
    }

    private fun move(state: ContentState) =
        jdbc.sql("UPDATE contents SET state = ? WHERE id = ?").params(state.name, reviewed.content).update()

    private fun state() = ContentState.valueOf(
        jdbc.sql("SELECT state FROM contents WHERE id = ?").param(reviewed.content).query(String::class.java).single(),
    )

    private fun assertNothingSaved() {
        assertEquals(0, jdbc.count("renders WHERE production_id = ?", production.id))
        assertEquals(0, jdbc.count("assets WHERE channel_id = ? AND source_mode = 'LOCAL'", channel))
    }
}
