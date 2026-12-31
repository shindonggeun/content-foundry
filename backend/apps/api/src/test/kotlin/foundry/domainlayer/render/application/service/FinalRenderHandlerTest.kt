package foundry.domainlayer.render.application.service

import foundry.domainlayer.asset.application.port.out.AssetReferenceKind
import foundry.domainlayer.asset.application.port.out.AssetStore
import foundry.domainlayer.asset.application.service.AssetRetentionCheck
import foundry.domainlayer.asset.application.service.GeneratedAssets
import foundry.domainlayer.asset.application.service.GeneratedFile
import foundry.domainlayer.asset.domain.model.ImportFormat
import foundry.domainlayer.asset.domain.model.RightsStatus
import foundry.domainlayer.audio.application.service.SoundPlanService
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
import foundry.domainlayer.job.domain.model.EventEnvelope
import foundry.domainlayer.job.domain.model.JobProblem
import foundry.domainlayer.job.domain.model.JobRevision
import foundry.domainlayer.job.domain.model.JobType
import foundry.domainlayer.job.domain.model.NewJob
import foundry.domainlayer.job.domain.model.PermanentJobException
import foundry.domainlayer.job.domain.model.RetryableJobException
import foundry.domainlayer.notification.application.service.NotificationIntake
import foundry.domainlayer.notification.application.service.NotificationRequests
import foundry.domainlayer.notification.domain.model.NOTIFICATION_TOPIC
import foundry.domainlayer.production.application.service.Productions
import foundry.domainlayer.production.domain.model.Production
import foundry.domainlayer.production.domain.model.RenderJob
import foundry.domainlayer.production.domain.model.SceneStep
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.render.adapter.out.remotion.RemotionEngine
import foundry.domainlayer.render.application.port.out.RenderEngine
import foundry.domainlayer.render.application.port.out.RenderInputReader
import foundry.domainlayer.render.application.port.out.RenderStore
import foundry.domainlayer.render.application.port.out.RenderWorkspace
import foundry.domainlayer.render.domain.model.MusicUse
import foundry.domainlayer.render.domain.model.RejectedStage
import foundry.domainlayer.render.domain.model.RenderProblem
import foundry.domainlayer.render.domain.model.RenderProblemCode
import foundry.domainlayer.render.domain.model.RenderRejectedException
import foundry.domainlayer.render.domain.model.RenderedVideo
import foundry.domainlayer.render.domain.model.TimelineProblem
import foundry.domainlayer.render.domain.model.TimelineProblemCode
import foundry.domainlayer.render.domain.model.TimelineRejectedException
import foundry.domainlayer.storage.application.port.out.ObjectStorage
import foundry.domainlayer.storage.domain.model.FinalKey
import foundry.global.hash.sha256Hex
import foundry.support.AppNarration
import foundry.support.Contracts
import foundry.support.FakeRenderer
import foundry.support.NARRATION_WAV
import foundry.support.ReviewedProduction
import foundry.support.StorageApiTest
import foundry.support.addAsset
import foundry.support.addChannel
import foundry.support.addClearedUntil
import foundry.support.addMember
import foundry.support.addNarrationVoice
import foundry.support.addUser
import foundry.support.blocksAnother
import foundry.support.channelRows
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
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/**
 * P3-44: 접수한 제작 하나가 어디에서 멈추거나 무엇이 바뀌어도 완성본은 하나이고, 확인한 것과 다른 완성본은 남지 않는다.
 * P3-60: 완성본이 생기면 2차 확인을 한 번만 알린다.
 * P3-50: 권리가 유효한 음악과 효과음을 넣고, 넣을 수 없으면 음악 없이 완성하며 이유를 남긴다.
 */
@StorageApiTest
class FinalRenderHandlerTest @Autowired constructor(
    private val jdbc: JdbcClient,
    private val beans: BeanFactory,
    private val transactions: TransactionTemplate,
    private val productions: Productions,
    private val timelines: ProductionTimelines,
    private val sounds: SoundPlanService,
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
    private val outbox: OutboxStore,
    private val notifications: NotificationRequests,
    private val notificationIntake: NotificationIntake,
    passwords: PasswordHasher,
) {
    /** 작업하는 동안 생기는 변화와 작업에 남는 이유. */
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

    /** 렌더한 횟수. */
    private var rendered = 0
    private var rounds = 0

    /** 렌더 실행기가 받은 타임라인. */
    private val timelineJsons = mutableListOf<String>()

    @BeforeEach
    fun accept() {
        reviewed = ReviewedProduction(beans, actor, channel)
        reviewed.clips.forEach { upload(it) }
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
        val alert = jdbc.sql("SELECT envelope -> 'payload' ->> 'kind' AS kind, envelope ->> 'traceId' AS trace_id FROM outbox_events WHERE $ALERTS")
            .params(NOTIFICATION_TOPIC, reviewed.content.toString()).query().singleRow()
        assertEquals(listOf("SECOND_REVIEW_READY", job.traceId), listOf(alert["kind"], alert["trace_id"]))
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

    /** 목소리는 -18 LUFS 이고 음악은 -17 LUFS 다. 15 LU 아래로 낮추면 -16 dB 다. */
    @Test
    fun `music and a sound at each scene change join the voices`() {
        val music = track()
        val transition = track("TRANSITION", durationMs = 800)
        track("EMPHASIS", durationMs = 300)
        val job = accepted()
        run(job)
        assertEquals("INCLUDED", record("music"))
        assertEquals(listOf(Sound("MUSIC", music, 0, -16), Sound("EFFECT", transition, 5000, -12)), lastPlan())
        assertEquals(1, plans())
        val plan = jdbc.sql("SELECT id FROM sound_plans WHERE content_id = ?").param(reviewed.content).query(UUID::class.java).single()
        assertEquals("$plan", record("soundPlanId"))
        assertEquals(4, jdbc.count("renders r, jsonb_array_elements(r.check_record -> 'inputs') WHERE r.production_id = ?", production.id))
        // 승인 대상에 넣을 해시는 소리까지 더한 것이다
        val sha256 = jdbc.sql("SELECT timeline_sha256 FROM renders WHERE production_id = ?").param(production.id).query(String::class.java).single()
        assertEquals(record("timelineSha256"), sha256)
        assertEquals(1, jdbc.count("assets WHERE channel_id = ? AND source_note = ?", channel, "완성본 타임라인 $sha256"))
        val audit = "audit_log WHERE action = 'SOUND_PLAN_RECORDED' AND entity_id = ? AND actor_id = ? AND trace_id = ?"
        assertEquals(1, jdbc.count(audit, plan, owner.id, job.traceId))
        assertEquals(true, AssetReferenceKind.SOUND_PLAN in references(music))
        assertEquals(true, AssetReferenceKind.SOUND_PLAN in references(transition))
    }

    @Test
    fun `sounds that cannot be used leave the voices alone`() {
        track(rights = null)
        listOf("MUSIC", "TRANSITION").forEach { track(it, rights = "now() - interval '1 hour'") }
        track(durationMs = 11_999)
        run(accepted())
        assertEquals("NO_USABLE_TRACK", record("music"))
        assertEquals(emptyList<Sound>(), lastPlan())
        assertEquals(1 to ContentState.REVIEW_REQUIRED, rendered to state())
    }

    /** 음량을 재지 못하면 음악을 맞출 수 없다. 효과음은 크기가 정해져 있어 넣는다. */
    @Test
    fun `voices that cannot be measured get no music`() {
        track()
        val transition = track("TRANSITION", durationMs = 800)
        handler(measured = { null }).run(accepted(), Lease())
        assertEquals("VOICE_NOT_MEASURED", record("music"))
        assertEquals(listOf(Sound("EFFECT", transition, 5000, -12)), lastPlan())
    }

    /** 모자란 크기를 올림해 낮춘다. 내리면 렌더가 다시 거절한다. */
    @Test
    fun `music that buries a voice is lowered once`() {
        val music = track()
        run(accepted()) { if (it == -16) throw buried(0.1, 2.2) }
        assertEquals("INCLUDED" to listOf(Sound("MUSIC", music, 0, -19)), record("music") to lastPlan())
        assertEquals(listOf(2, 2), listOf(rendered, plans()))
    }

    @ParameterizedTest
    @CsvSource("1.0, 3, 두 번 다 가린다", ", 2, 크기를 재지 못했다", "24.1, 2, 더 낮출 수 없다")
    fun `music that still buries a voice is left out`(shortLu: Double?, tries: Int, reason: String) {
        track()
        val transition = track("TRANSITION", durationMs = 800)
        run(accepted()) { if (it != null) throw buried(0.5, shortLu) }
        assertEquals("UNDER_VOICE", record("music"), reason)
        assertEquals(listOf(Sound("EFFECT", transition, 5000, -12)), lastPlan())
        assertEquals(listOf(tries, tries), listOf(rendered, plans()))
        assertEquals(1, jdbc.count("assets WHERE channel_id = ? AND source_mode = 'LOCAL'", channel))
    }

    /** 음원을 고른 뒤 파일을 읽기 전에 철회됐다. 다시 고르면 그 음원은 빠진다. */
    @Test
    fun `rights revoked while planning undo the plan`() {
        jdbc.sql("UPDATE assets SET rights_status = 'NOT_PUBLISHABLE' WHERE id = ?").param(track()).update()
        val failure = assertThrows(RetryableJobException::class.java) { run(accepted()) }
        assertEquals("SOUND_RIGHTS_CHANGED" to 0, failure.errorCode to plans())
        assertNothingSaved()
    }

    /** 등록한 길이가 실제와 다르거나 깨진 음원이다. 확인한 제작을 음원 때문에 멈추지 않는다. */
    @ParameterizedTest
    @CsvSource("INPUT_FILE_UNUSABLE, SOUND_FILE_UNUSABLE", "PEAK_TOO_HIGH, PEAK_TOO_HIGH")
    fun `sounds the renderer refuses leave the voices alone`(code: RenderProblemCode, reason: String) {
        track("TRANSITION", durationMs = 800)
        track()
        run(accepted()) { if (rendered == 1) throw refused(code, sceneNo = null) }
        assertEquals(reason to null, record("music") to record("soundPlanId"))
        assertEquals(2, rendered)
    }

    @Test
    fun `a sound file missing from the storage leaves the voices alone`() {
        storage.deleteFinal(FinalKey(channel, track(), "mp3"))
        run(accepted())
        assertEquals("SOUND_FILE_UNUSABLE" to 1, record("music") to rendered)
    }

    /** 목소리만으로도 너무 크면 소리의 탓이 아니다. */
    @Test
    fun `a peak that stays too high without the sounds is refused`() {
        track()
        assertStops("RENDER_INPUT_REJECTED", accepted()) { throw refused(RenderProblemCode.PEAK_TOO_HIGH, sceneNo = null) }
        assertEquals(2, rendered)
        assertNothingSaved()
    }

    /** 장면의 파일이면 소리를 빼도 고쳐지지 않는다. */
    @Test
    fun `an unusable scene file is not blamed on the sounds`() {
        track()
        assertStops("RENDER_INPUT_REJECTED", accepted()) { throw refused(RenderProblemCode.INPUT_FILE_UNUSABLE, sceneNo = 1) }
        assertEquals(1, rendered)
        assertNothingSaved()
    }

    /** 음악을 빼도 고쳐지지 않는 문제다. */
    @Test
    fun `another problem beside the buried voice is not retried`() {
        track()
        assertStops("RENDER_INPUT_REJECTED", accepted()) {
            throw RenderRejectedException(
                RejectedStage.INPUT, "자막이 화면을 벗어납니다",
                listOf(RenderProblem(RenderProblemCode.VOICE_UNDER_MUSIC, 1, 1.0), RenderProblem(RenderProblemCode.CAPTION_OVERFLOW, 2)),
            )
        }
        assertEquals(1, rendered)
        assertNothingSaved()
    }

    /** 계획만 적고 렌더하다 죽었다. 같은 목소리와 음원이면 같은 계획이다. */
    @Test
    fun `a restart after planning keeps the plan`() {
        track()
        track("TRANSITION", durationMs = 800)
        val job = accepted()
        assertThrows(RetryableJobException::class.java) { run(job) { error("렌더하다 죽었다") } }
        val planned = lastPlan()
        track()
        run(restarted(job))
        assertEquals(planned to 1, lastPlan() to plans())
        assertEquals(1, jdbc.count("renders WHERE production_id = ?", production.id))
    }

    @ParameterizedTest
    @EnumSource(Change::class)
    fun `a change while measuring leaves no plan`(change: Change) {
        track()
        val failure = assertThrows(PermanentJobException::class.java) {
            handler(measured = { it.also { change.apply(this) } }).run(accepted(), Lease())
        }
        assertEquals(change.code to 0, failure.errorCode to rendered)
        assertEquals(0, plans())
        assertNothingSaved()
    }

    @Test
    fun `a job that lost its lease or is stopping writes no plan`() {
        track()
        val job = accepted()
        handler(measured = { lufs ->
            lufs.also { jdbc.sql("UPDATE jobs SET lease_until = now() - interval '1 second' WHERE id = ?").param(job.id).update() }
        }).run(job, Lease())
        handler(measured = { it.also { Thread.currentThread().interrupt() } }).run(restarted(job), Lease())
        assertEquals(true, Thread.interrupted())
        assertEquals(listOf(0, 0), listOf(rendered, plans()))
        assertNothingSaved()
    }

    /** 파일은 저장했지만 행을 적지 못하고 죽었다. 다시 실행한 작업이 그 파일을 쓴다. */
    @Test
    fun `a restart after the file was stored does not encode again`() {
        val broken = object : RenderStore by renders {
            override fun insert(
                production: Production, jobId: UUID, assetId: UUID, timelineSha256: String, recordJson: String, music: MusicUse,
            ) = error("커밋하기 전에 연결이 끊겼다")
        }
        track()
        track("TRANSITION", durationMs = 800)
        val job = accepted()
        val failure = assertThrows(RetryableJobException::class.java) { handler(renders = broken).run(job, Lease()) }
        assertEquals("RENDER_NOT_SAVED", failure.errorCode)
        assertNothingSaved()
        assertEquals(ContentState.RENDERING, state())

        run(restarted(job))
        assertEquals(ContentState.REVIEW_REQUIRED, state())
        assertEquals(1, jdbc.count("renders WHERE production_id = ? AND check_record -> 'encoded' = 'false'", production.id))
        assertEquals("INCLUDED" to 1, record("music") to plans())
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
        assertEquals(1, alerts())
    }

    /** 알리지 못한 완성본을 남기지 않는다. 파일은 이미 올렸으므로 다시 인코딩하지 않는다. */
    @Test
    fun `a video whose alert cannot be written is saved by the next run`() {
        val broken = object : OutboxStore by outbox {
            override fun append(topicSuffix: String, partitionKey: String, envelope: EventEnvelope) =
                error("커밋하기 전에 연결이 끊겼다")
        }
        val job = accepted()
        val failure = assertThrows(RetryableJobException::class.java) {
            handler(notifications = NotificationRequests(broken, notificationIntake)).run(job, Lease())
        }
        assertEquals("RENDER_NOT_SAVED", failure.errorCode)
        assertNothingSaved()
        run(restarted(job))
        assertEquals(1, jdbc.count("renders WHERE production_id = ? AND check_record -> 'encoded' = 'false'", production.id))
        assertEquals(1, alerts())
    }

    /** 다시 만든 완성본도 다시 확인해야 한다. */
    @Test
    fun `the video of the next production asks for a review again`() {
        run(accepted())
        reviewed.link(reviewed.scenes[0]).also { upload(it) }
        production = reviewed.start()
        move(ContentState.RENDER_READY)
        run(accepted())
        assertEquals(2, alerts())
    }

    /** 작업을 끝내기 전에 사람이 완성본을 승인하거나 반려했다. 다시 실행한 작업이 그 결정을 되돌리지 않는다. */
    @ParameterizedTest
    @EnumSource(ContentState::class, names = ["APPROVED", "ASSETS_PENDING"])
    fun `a restart after the video was decided leaves the decision alone`(decided: ContentState) {
        val job = accepted()
        run(job)
        move(decided)
        val again = restarted(job)
        val before = jdbc.channelRows(channel)
        run(again)
        assertEquals(before, jdbc.channelRows(channel))
        assertEquals(1 to decided, rendered to state())
    }

    /** 커밋됐지만 응답을 잃은 것은 실패가 아니다. */
    @Test
    fun `a lost answer to the commit is not a failure`() {
        val lost = object : TransactionOperations {
            override fun <T> execute(action: TransactionCallback<T>): T {
                val result = transactions.execute(action)
                if (renders.exists(production)) error("커밋 응답 유실")
                @Suppress("UNCHECKED_CAST")
                return result as T
            }
        }
        handler(transactions = lost).run(accepted(), Lease())
        assertEquals(1 to ContentState.REVIEW_REQUIRED, rendered to state())
        assertEquals(1, jdbc.count("renders WHERE production_id = ?", production.id))
        assertEquals(1, alerts())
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
        run(job) { transactions.executeWithoutResult { intake.cancelUnfinished(actor.userId, channel, listOf(job.id), "trace") } }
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

    /** P3-57. 렌더하는 동안 발음 사전을 고치고 새로 계획해도 확인한 음성으로 만든 완성본이 남는다. */
    @Test
    fun `the confirmed voices are used even if the dictionary changes while rendering`() {
        val narration = narrated()
        val voices = narration.speak(narration.plan(reviewed.revision.id))
        voices.forEach { upload(it, "wav", "audio/wav", NARRATION_WAV) }
        production = reviewed.start()
        run(accepted()) {
            narration.pronounce("케이블" to "해저 전선")
            narration.plan(reviewed.revision.id)
        }
        assertEquals(ContentState.REVIEW_REQUIRED, state())
        assertEquals((reviewed.clips + voices).toSet(), usedFiles())
        // 가짜 음성이 들어간 완성본은 공개할 수 없다
        assertEquals("MOCK" to "NOT_PUBLISHABLE", videoRights())
    }

    @Test
    fun `music joins the voices the app made`() {
        val narration = narrated()
        val voices = narration.speak(narration.plan(reviewed.revision.id))
        voices.forEach { upload(it, "wav", "audio/wav", NARRATION_WAV) }
        val music = track()
        production = reviewed.start()
        run(accepted())
        assertEquals("INCLUDED", record("music"))
        assertEquals(listOf(music), lastPlan().map { it.asset })
        assertEquals((reviewed.clips + voices + music).toSet(), usedFiles())
    }

    @Test
    fun `approving the script again while rendering its voices leaves no video`() {
        val narration = narrated()
        narration.speak(narration.plan(reviewed.revision.id)).forEach { upload(it, "wav", "audio/wav", NARRATION_WAV) }
        production = reviewed.start()
        assertStops("APPROVAL_STALE", accepted()) { reviewed.script.decide(reviewed.revision) }
        assertEquals(1, rendered)
        assertNothingSaved()
    }

    /** 접수가 먼저 막는다. 그래도 영상의 목소리로 대신하지 않는다. */
    @Test
    fun `a line without its voice is not replaced by the voice of the video`() {
        val narration = narrated()
        narration.plan(reviewed.revision.id)
        production = reviewed.start()
        // 음성이 빠진 줄 계획은 확인한 것이 될 수 없다
        assertStops("PRODUCTION_SUPERSEDED", accepted())
        assertEquals(0 to ContentState.RENDER_READY, rendered to state())
    }

    /** P3-53. 모든 장면에 만든 영상이 있어도 연결한 장면은 연결한 것을 쓴다. 음성은 공개할 수 있어 완성본의 권리는 장면 영상이 정한다. */
    @ParameterizedTest
    @CsvSource("0, MOCK, NOT_PUBLISHABLE", "1, MOCK, NOT_PUBLISHABLE", "2, LOCAL, REVIEW_REQUIRED")
    fun `scenes without a linked video use the silent ones made for the production`(linked: Int, source: String, rights: String) {
        val narration = narrated()
        val track = narration.plan(reviewed.revision.id)
        val voices = track.lines.map {
            jdbc.addNarrationVoice(channel, it, track.voiceId, source = "OFFICIAL_API", commercial = true, rights = "CLEARED")
        }
        voices.forEach { upload(it, "wav", "audio/wav", NARRATION_WAV) }
        reviewed.scenes.drop(linked).forEach { reviewed.unlink(it) }
        production = reviewed.start()
        val made = reviewed.scenes.map { reviewed.generate(production, it) }.onEach { upload(it) }
        run(accepted())
        assertEquals(ContentState.REVIEW_REQUIRED, state())
        assertEquals((reviewed.clips.take(linked) + made.drop(linked) + voices).toSet(), usedFiles())
        assertEquals(false, "sourceAudio" in timelineJsons.single())
        assertEquals(source to rights, videoRights())
    }

    @Test
    fun `a scene without a video of this production is not rendered`() {
        narrated().let { it.speak(it.plan(reviewed.revision.id)) }
        reviewed.unlink(reviewed.scenes[1])
        production = reviewed.start()
        assertUnusable(2, TimelineProblemCode.SCENE_VISUAL_MISSING, "장면에 쓸 그림이나 영상이 없습니다")
        reviewed.generate(production, reviewed.scenes[1])
        production = reviewed.start()
        assertUnusable(2, TimelineProblemCode.SCENE_VISUAL_MISSING, "장면에 쓸 그림이나 영상이 없습니다")
        // 영상은 그림에서 시작하므로, 영상이 실패한 장면에는 그림만 남는다
        reviewed.generate(production, reviewed.scenes[1], step = SceneStep.IMAGE)
        assertUnusable(2, TimelineProblemCode.SCENE_VISUAL_MISSING, "장면에 쓸 그림이나 영상이 없습니다")
    }

    /** 승인한 5초는 덮지만 음성이 늘린 장면보다 짧다. 연결한 것이 짧으면 긴 영상을 만들어 두었어도 바꾸지 않는다. */
    @Test
    fun `a video shorter than the voice of its scene is not rendered`() {
        narrated().let { it.speak(it.plan(reviewed.revision.id), durationMs = 6_000) }
        reviewed.unlink(reviewed.scenes[0])
        production = reviewed.start()
        reviewed.generate(production, reviewed.scenes[0], durationMs = 6_033)
        assertUnusable(1, TimelineProblemCode.SCENE_VIDEO_SHORT, "영상이 6033ms로 장면 6034ms보다 짧습니다")

        val linked = reviewed.link(reviewed.scenes[0])
        jdbc.sql("UPDATE assets SET duration_ms = 6000 WHERE id = ?").param(linked).update()
        production = reviewed.start()
        reviewed.generate(production, reviewed.scenes[0])
        assertUnusable(1, TimelineProblemCode.SCENE_VIDEO_SHORT, "영상이 6000ms로 장면 6034ms보다 짧습니다")
    }

    /** P3-59. 접수가 먼저 막는다. 40초 음성 둘이라 전체와 둘째 장면이 60초를 넘는다. */
    @Test
    fun `voices that run past the video name the scene to fix`() {
        narrated().let { it.speak(it.plan(reviewed.revision.id), durationMs = 40_000) }
        production = reviewed.start()
        val failure = assertThrows(PermanentJobException::class.java) { run(accepted()) }
        assertEquals("TIMELINE_REJECTED", failure.errorCode)
        assertEquals(setOf(JobProblem("NARRATION_UNUSABLE"), JobProblem("NARRATION_UNUSABLE", 2)), failure.problems.toSet())
        assertEquals(0 to ContentState.RENDER_READY, rendered to state())
    }

    /** 만든 영상에는 사람이 확인한 목소리가 없다. */
    @Test
    fun `a production that uses the voices of its videos never takes a made one`() {
        reviewed.unlink(reviewed.scenes[0])
        production = reviewed.start()
        reviewed.generate(production, reviewed.scenes[0])
        assertUnusable(1, TimelineProblemCode.SCENE_VISUAL_MISSING, "장면에 쓸 그림이나 영상이 없습니다")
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

    /** 앱이 음성을 만드는 채널의 콘텐츠로 바꾼다. */
    private fun narrated(): AppNarration = AppNarration(beans, actor, channel).also {
        reviewed = ReviewedProduction(beans, actor, channel)
        reviewed.clips.forEach { clip -> upload(clip) }
        move(ContentState.RENDER_READY)
    }

    private fun addChannel() = jdbc.addChannel().also { jdbc.addMember(it, owner, "OWNER") }

    private fun references(asset: UUID) = checkNotNull(transactions.execute { retention.recheck(actor, channel, asset) })
        .also { assertEquals(false, it.eligibleForDeletion) }.references.map { it.kind }

    private fun handler(
        renders: RenderStore = this.renders, transactions: TransactionOperations = this.transactions,
        notifications: NotificationRequests = this.notifications, measured: (Int?) -> Int? = { it }, during: (Int?) -> Unit = {},
    ): FinalRenderHandler {
        val remotion = RemotionEngine(FakeRenderer.settings(root), pollInterval = Duration.ofMillis(50))
        val engine = object : RenderEngine {
            override fun <T> use(inputBytes: Long, work: (RenderWorkspace) -> T): T =
                remotion.use(inputBytes) { work(Watched(it, measured, during)) }
        }
        val videos = VideoRenders(inputs, engine, storage, GeneratedAssets(assets, storage))
        return FinalRenderHandler(productions, timelines, sounds, videos, renders, contents, jobs, completion, notifications, transactions)
    }

    private fun captionPreset(timelineJson: String) = Contracts.json.readTree(timelineJson)["captionPresetId"].asString()

    /** 목소리를 잰 뒤와 렌더하기 전에 끼어든다. [during] 은 계획한 음악의 크기를 받는다. */
    private inner class Watched(
        private val workspace: RenderWorkspace, private val measured: (Int?) -> Int?, private val during: (Int?) -> Unit,
    ) : RenderWorkspace by workspace {
        override fun measureVoices(timelineJson: String): Int? = measured(workspace.measureVoices(timelineJson))

        override fun render(timelineJson: String, soundPlanJson: String?): RenderedVideo {
            rendered++
            timelineJsons += timelineJson
            during(soundPlanJson?.let(Contracts.json::readTree)?.get("music")?.path("gainDb")?.takeIf { it.isNumber }?.intValue())
            return workspace.render(timelineJson, soundPlanJson)
        }
    }

    private fun buried(vararg shortLu: Double?) = RenderRejectedException(
        RejectedStage.INPUT, "음악이 목소리를 가립니다",
        shortLu.mapIndexed { index, short -> RenderProblem(RenderProblemCode.VOICE_UNDER_MUSIC, index + 1, short) },
    )

    private fun refused(code: RenderProblemCode, sceneNo: Int?) =
        RenderRejectedException(RejectedStage.INPUT, "거절", listOf(RenderProblem(code, sceneNo)))

    private fun run(job: AcceptedJob, during: (Int?) -> Unit = {}) = handler(during = during).run(job, Lease())

    private fun assertStops(code: String, job: AcceptedJob, during: (Int?) -> Unit = {}) =
        assertEquals(code, assertThrows(PermanentJobException::class.java) { run(job, during) }.errorCode)

    private fun assertUnusable(sceneNo: Int, code: TimelineProblemCode, reason: String) {
        val failure = assertThrows(PermanentJobException::class.java) { run(accepted()) }
        val problems = (failure.cause as? TimelineRejectedException)?.problems
        assertEquals("TIMELINE_REJECTED" to listOf(TimelineProblem(sceneNo, code, reason)), failure.errorCode to problems)
        assertEquals(listOf(JobProblem(code.name, sceneNo)), failure.problems)
        assertEquals(0 to ContentState.RENDER_READY, rendered to state())
        assertNothingSaved()
    }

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

    private fun upload(
        asset: UUID, extension: String = "mp4", mediaType: String = "video/mp4", bytes: ByteArray = ReviewedProduction.CLIP,
    ) = storage.putIfAbsent(
        FinalKey(channel, asset, extension), bytes.inputStream(), bytes.size.toLong(), mediaType, Duration.ofSeconds(10),
    )

    private data class Sound(val role: String, val asset: UUID, val startMs: Int, val gainDb: Int)

    /** 이 콘텐츠의 마지막 계획. */
    private fun lastPlan(): List<Sound> = jdbc.sql(
        """
        SELECT i.role, t.asset_id, i.start_ms, i.gain_db FROM sound_plan_items i JOIN audio_tracks t ON t.id = i.track_id
        WHERE i.plan_id = (SELECT id FROM sound_plans WHERE content_id = ? ORDER BY plan_no DESC LIMIT 1) ORDER BY i.seq
        """,
    ).param(reviewed.content).query { rs, _ ->
        Sound(rs.getString("role"), rs.getObject("asset_id", UUID::class.java), rs.getInt("start_ms"), rs.getInt("gain_db"))
    }.list()

    /** 이 제작의 완성본에 들어간 파일. */
    private fun usedFiles(): Set<UUID> = jdbc.sql(
        "SELECT (input ->> 'id')::uuid FROM renders, jsonb_array_elements(check_record -> 'inputs') input WHERE production_id = ?",
    ).param(production.id).query(UUID::class.java).list().filterNotNull().toSet()

    private fun plans() = jdbc.count("sound_plans WHERE content_id = ?", reviewed.content)

    private fun record(field: String): String? =
        jdbc.sql("SELECT check_record ->> ? FROM renders WHERE production_id = ?").params(field, production.id).query { rs, _ -> rs.getString(1) }.list().single()

    /** 파일까지 둔 음원. [rights] 는 권리가 끝나는 시각의 SQL 이고, null 이면 권리를 확인하지 않았다. 파일의 ID 를 돌려준다. */
    private fun track(use: String = "MUSIC", durationMs: Int = 60_000, rights: String? = "now() + interval '1 day'"): UUID {
        val bytes = "소리 ${UUID.randomUUID()}".toByteArray()
        val asset = UUID.randomUUID()
        val file = GeneratedFile(channel, asset, ImportFormat.MP3)
        val files = GeneratedAssets(assets, storage)
        files.put(file, bytes)
        transactions.executeWithoutResult {
            val status = if (rights == null) RightsStatus.REVIEW_REQUIRED else RightsStatus.CLEARED
            files.record(file, sha256Hex(bytes), bytes.size.toLong(), durationMs, SourceMode.MANUAL_IMPORT, status, "시험")
        }
        val track = UUID.randomUUID()
        val music = use == "MUSIC"
        jdbc.sql(
            """
            INSERT INTO audio_tracks (id, channel_id, asset_id, kind, title, mood, loudness_lufs, effect_purpose)
            VALUES (?, ?, ?, ?, '소리', ?, ?, ?)
            """,
        ).params(
            listOf(track, channel, asset, if (music) "MUSIC" else "EFFECT", "calm".takeIf { music }, (-17).takeIf { music }, use.takeUnless { music }),
        ).update()
        rights?.let { jdbc.addClearedUntil(track, jdbc.addAsset(channel, kind = "IMAGE"), owner, it) }
        return asset
    }

    private fun videoRights(): Pair<String, String> = jdbc.sql(
        "SELECT a.source_mode, a.rights_status FROM assets a JOIN renders r ON r.asset_id = a.id WHERE r.production_id = ?",
    ).param(production.id).query { rs, _ -> rs.getString(1) to rs.getString(2) }.single()

    private fun move(state: ContentState) =
        jdbc.sql("UPDATE contents SET state = ? WHERE id = ?").params(state.name, reviewed.content).update()

    private fun state() = ContentState.valueOf(
        jdbc.sql("SELECT state FROM contents WHERE id = ?").param(reviewed.content).query(String::class.java).single(),
    )

    private fun assertNothingSaved() {
        assertEquals(0, jdbc.count("renders WHERE production_id = ?", production.id))
        assertEquals(0, jdbc.count("assets WHERE channel_id = ? AND source_mode = 'LOCAL'", channel))
        assertEquals(0, alerts())
    }

    /** 이 콘텐츠의 알림 요청. */
    private fun alerts() = jdbc.count("outbox_events WHERE $ALERTS", NOTIFICATION_TOPIC, reviewed.content.toString())

    private companion object {
        const val ALERTS = "topic_suffix = ? AND envelope -> 'payload' ->> 'subjectId' = ?"
    }
}
