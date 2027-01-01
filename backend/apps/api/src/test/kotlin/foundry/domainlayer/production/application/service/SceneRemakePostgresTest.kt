package foundry.domainlayer.production.application.service

import foundry.domainlayer.asset.application.port.out.AssetReferenceKind
import foundry.domainlayer.asset.application.service.AssetRetentionCheck
import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.ContentState
import foundry.domainlayer.content.domain.model.RevisionDraft
import foundry.domainlayer.content.domain.model.SceneDraft
import foundry.domainlayer.job.application.port.out.JobStore
import foundry.domainlayer.job.application.port.out.OutboxStore
import foundry.domainlayer.job.application.port.out.ProductionPauseStore
import foundry.domainlayer.job.application.service.JobCompletion
import foundry.domainlayer.job.domain.model.ProductionPause
import foundry.domainlayer.production.domain.model.Production
import foundry.domainlayer.production.domain.model.ProductionStop
import foundry.domainlayer.production.domain.model.RenderJob
import foundry.domainlayer.production.domain.model.SceneStep
import foundry.domainlayer.production.domain.model.sceneAssetJobId
import foundry.domainlayer.provider.domain.model.Capability
import foundry.domainlayer.provider.domain.model.UsageUnit
import foundry.domainlayer.render.application.service.ProductionTimelines
import foundry.support.AppNarration
import foundry.support.Contracts
import foundry.support.PostgresApiTest
import foundry.support.ReviewedProduction
import foundry.support.SceneRemakeScreen
import foundry.support.TestAccount
import foundry.support.addChannel
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.apiPort
import foundry.support.assertError
import foundry.support.channelRows
import foundry.support.concurrently
import foundry.support.count
import foundry.support.editContent
import foundry.support.errorWithoutTraceId
import foundry.support.json
import foundry.support.putJob
import foundry.support.randomKey
import foundry.support.rewriteAssets
import foundry.support.sampleDraft
import foundry.support.sceneJobs
import foundry.support.setContentState
import foundry.support.startApi
import foundry.support.toBody
import foundry.support.whileFailing
import foundry.support.whileLocked
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.transaction.support.TransactionTemplate
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture

/**
 * P3-64. 완성본에서 앱이 만든 장면 하나만 다시 만드는 접수. 고른 장면만 사고, 나머지는 앞 제작의 파일을 쓴다. 2차 확인의 승인은
 * SceneRemakeApprovalPostgresTest 가, 실행과 완성본은 FirstReviewToVideoTest 가 본다.
 */
@PostgresApiTest
@TestPropertySource(properties = ["foundry.first-review.generate=true"])
class SceneRemakePostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val productions: Productions,
    private val timelines: ProductionTimelines,
    private val pauses: ProductionPauseStore,
    private val retention: AssetRetentionCheck,
    private val jobs: JobStore,
    private val outbox: OutboxStore,
    private val transactions: TransactionTemplate,
    private val passwords: PasswordHasher,
    private val beans: BeanFactory,
) {
    /** 완성본을 본 뒤에 앞 제작을 무효로 만드는 변화. 콘텐츠의 상태는 그대로다. */
    enum class Change(val apply: SceneRemakePostgresTest.() -> Unit) {
        CLIP({ mine.link(mine.scenes[1], voiceChecked = false) }),
        LINKED({ mine.link(mine.scenes[0], voiceChecked = false) }),
        EVIDENCE({ mine.decideEvidence(ApprovalDecision.REJECT) }),
        TOPIC({ jdbc.sql("UPDATE topics SET title = '바뀐 주제' WHERE id = ?").param(mine.topic).update() }),
        SCRIPT_REAPPROVED({ mine.script.decide(mine.revision) }),
        SCRIPT_EDITED({
            val version = jdbc.sql("SELECT version FROM contents WHERE id = ?").param(mine.content).query(Int::class.java).single()
            assertEquals(200, editContent(port, session, mine.content, sampleDraft.toBody(), "\"$version\"").statusCode())
        }),
    }

    private val owner = jdbc.addUser(passwords)
    private val actor = Actor(owner.id, owner.loginId, admin = false)
    private val session = owner.openSession(port)
    private lateinit var account: TestAccount
    private lateinit var channel: UUID
    private lateinit var narration: AppNarration
    private lateinit var mine: ReviewedProduction
    private lateinit var screen: SceneRemakeScreen

    /** 둘째 장면에만 영상을 연결한 완성본. */
    private lateinit var first: Production

    /** [first] 의 완성본에 든 영상. 장면 순서다. */
    private lateinit var videos: List<UUID>

    @BeforeEach
    fun finishFirst() {
        account = TestAccount(jdbc, model = "fake").apply {
            leaveAlone()
            price(UsageUnit.SECONDS, capability = Capability.VIDEO)
            listOf(UsageUnit.IMAGES, UsageUnit.SECONDS).forEach { pool("100", unit = it, at = Instant.now()) }
        }
        useScenes(3, linked = setOf(1))
    }

    /** 앱이 만든 음성을 쓰는 새 채널의 완성본. [linked] 의 장면에는 영상을 연결한다. */
    private fun useScenes(count: Int, linked: Set<Int> = emptySet()) {
        channel = jdbc.addChannel().also { jdbc.addMember(it, owner, "OWNER") }
        narration = AppNarration(beans, actor, channel)
        val draft = RevisionDraft(
            "제목", List(count) { SceneDraft(5000, "문장 ${it + 1}입니다", "문장 ${it + 1}", imagePrompt = "picture $it", videoPrompt = "motion $it") },
        )
        mine = ReviewedProduction(beans, actor, channel, draft, voiceChecked = false)
        mine.scenes.filterIndexed { index, _ -> index !in linked }.forEach(mine::unlink)
        narration.speak(narration.plan(mine.revision.id))
        screen = SceneRemakeScreen(beans, port, mine, session)
        first = screen.accept()
        videos = screen.finish(first)
    }

    @Test
    fun `only the chosen scene is made again and the rest keep their files`() {
        // 앞 제작이 스스로 다시 만든 것은 새 제작의 한도에 들지 않는다
        jdbc.sql("INSERT INTO scene_regenerations (production_id, scene_id, channel_id, job_id) VALUES (?, ?, ?, ?)")
            .params(first.id, mine.scenes[0], channel, sceneAssetJobId(first.id, mine.scenes[0], SceneStep.IMAGE, 1)).update()
        val before = jdbc.channelRows(channel)
        val answer = screen.send(0, first).json("AcceptedProduction", 202)
        assertEquals(
            listOf("2", "false", "WAITING_DEPENDENCY"), listOf("productionNo", "finished", "jobStatus").map { answer[it].asString() },
        )
        val second = checkNotNull(productions.findCurrent(channel, mine.content))
        assertEquals("${second.id}", answer["productionId"].asString())
        assertEquals(mapOf("0:IMAGE1" to "READY", "0:VIDEO1<0:IMAGE1" to WAITING, "RENDER1<0:VIDEO1" to WAITING), jdbc.sceneJobs(mine, second))
        assertEquals(mapOf(mine.scenes[2] to videos[2]), productions.findGeneratedVideos(second))
        assertEquals("RENDER_READY", state())
        assertNull(mine.findStop(second))
        assertEquals(ProductionStop.PRODUCTION_SUPERSEDED, mine.findStop(first))

        // 제작 승인만 새것이고 앞에서 확인한 것과 같은 대상이다
        assertEquals(first.approvals.copy(production = second.approvals.production), second.approvals)
        assertNotEquals(first.approvals.production, second.approvals.production)
        assertEquals(target(first), target(second))

        val after = jdbc.channelRows(channel)
        assertEquals(
            setOf(
                "approvals", "productions", "scene_reuses", "jobs", "job_dependencies", "outbox_events", "contents", "audit_log",
                "idempotent_requests",
            ),
            after.keys.filter { after[it] != before[it] }.toSet(),
        )
        // 앞 제작과 완성본, 그 작업은 고치지 않는다
        (after.keys - "contents").forEach { assertEquals(emptyList<String>(), before.getValue(it) - after.getValue(it).toSet(), it) }
        assertEquals(
            mapOf(
                "contentId" to "${mine.content}", "previousState" to "REVIEW_REQUIRED", "previousProductionId" to "${first.id}",
                "sceneId" to "${mine.scenes[0]}", "jobId" to answer["jobId"].asString(),
            ),
            audited(second),
        )

        // 화면은 고른 장면의 진행만 보인다
        val current = screen.review()["currentProduction"]
        assertEquals(listOf("${second.id}", "true", "false"), listOf("productionId", "valid", "finished").map { current[it].asString() })
        assertEquals(listOf(1 to false), current["scenes"].values().map { it["sceneNo"].asInt() to it["regenerated"].asBoolean() })
    }

    /** 합성은 이 배치를 그대로 쓴다. */
    @Test
    fun `the new video shows the new file in the chosen scene only`() {
        val second = screen.remake(2, first)
        val shown = screen.finish(second)
        assertEquals(videos.take(2), shown.take(2))
        assertNotEquals(videos[2], shown[2])
        val timeline = transactions.execute {
            assertNull(productions.findStop(second))
            timelines.build(
                channel, productions.findScenes(second), checkNotNull(productions.findCaptionPreset(second)),
                productions.findNarrationTrack(second), productions.findGeneratedVideos(second),
            )
        }
        assertEquals(shown, timeline?.scenes?.map { it.assetId })
        assertEquals(videos.toSet() - videos[1], productions.findGeneratedVideos(first).values.toSet())
        assertEquals(2, jdbc.count("renders WHERE channel_id = ?", channel))
    }

    /** 다시 쓴 것을 또 다시 써도 처음 만든 결과를 가리킨다. 앞 제작의 끝나지 않은 작업은 취소한다. */
    @Test
    fun `a file used again points to the production that made it`() {
        useScenes(3)
        val second = screen.remake(0, first)
        val shown = screen.finish(second)
        assertEquals(listOf(second.id, first.id, first.id), makers(second))
        // 완성본을 적고 작업을 끝내기 전에 멈췄다
        jdbc.putJob(renderOf(second), "BLOCKED/APPROVAL_STALE")
        val third = screen.remake(1, second)
        assertEquals("CANCELLED", jdbc.sceneJobs(mine, second)["RENDER1<0:VIDEO1"])
        assertEquals(setOf("1:IMAGE1", "1:VIDEO1<1:IMAGE1", "RENDER1<1:VIDEO1"), jdbc.sceneJobs(mine, third).keys)
        val last = screen.finish(third)
        assertEquals(listOf(second.id, third.id, first.id), makers(third))
        assertEquals(listOf(shown[0], shown[2]), listOf(last[0], last[2]))
        assertEquals(4, jdbc.count("scene_reuses WHERE channel_id = ?", channel))
        assertEquals(5, jdbc.count("scene_assets WHERE channel_id = ? AND step = 'VIDEO'", channel))
        assertEquals(1, jdbc.count("(SELECT DISTINCT subject_hash FROM approvals WHERE channel_id = ? AND kind = 'PRODUCTION') hashes", channel))
    }

    /** 이전 API 로 되돌린 동안 다시 접수해 다시 쓰던 장면까지 만들었다. */
    @Test
    fun `a video made after all is used before the one taken from the earlier production`() {
        val second = screen.remake(0, first)
        mine.generate(second, mine.scenes[2], step = SceneStep.IMAGE)
        val made = mine.generate(second, mine.scenes[2])
        assertEquals(1, jdbc.count("scene_reuses WHERE production_id = ? AND scene_id = ?", second.id, mine.scenes[2]))
        assertEquals(mapOf(mine.scenes[2] to made), productions.findGeneratedVideos(second))
        assertEquals(videos[2], productions.findGeneratedVideos(first)[mine.scenes[2]])
        // 다음 제작이 다시 쓰는 것도 완성본에 든 그 영상이다
        assertEquals(made, screen.finish(second)[2])
        assertEquals(mapOf(mine.scenes[2] to made), productions.findGeneratedVideos(screen.remake(0, second)))
    }

    /** 완성본을 적은 합성 worker 가 작업을 끝내기 직전이다. */
    @Test
    fun `a render that was still finishing can no longer end its job`() {
        val render = renderOf(first)
        jdbc.putJob(render, "READY")
        val completion = JobCompletion(jobs, outbox, Duration.ofSeconds(60))
        val running = checkNotNull(
            transactions.execute {
                val generation = checkNotNull(jobs.find(channel, render)).dispatchGeneration
                jobs.startAttempt(render, generation, "worker", Duration.ofSeconds(60), UUID.randomUUID())
            },
        )
        val second = screen.remake(0, first)
        assertEquals("CANCELLED", jdbc.sceneJobs(mine, first).getValue("RENDER1<0:VIDEO1,2:VIDEO1"))
        val before = jdbc.channelRows(channel)
        assertEquals(false, transactions.execute { completion.heartbeat(running) })
        assertEquals(false, transactions.execute { completion.succeed(running) })
        assertNull(transactions.execute { completion.fail(running, RuntimeException("늦은 실패")) })
        assertEquals(before, jdbc.channelRows(channel))
        assertEquals("RENDER_READY" to second.id, state() to productions.findCurrent(channel, mine.content)?.id)
    }

    @Test
    fun `a content with one scene reuses nothing`() {
        useScenes(1)
        val second = screen.remake(0, first)
        assertEquals(setOf("0:IMAGE1", "0:VIDEO1<0:IMAGE1", "RENDER1<0:VIDEO1"), jdbc.sceneJobs(mine, second).keys)
        assertEquals(0, jdbc.count("scene_reuses WHERE channel_id = ?", channel))
        assertNotEquals(videos, screen.finish(second))
    }

    /** 고른 장면이 실패하면 1차 확인을 다시 접수해 그 장면만 이어 만든다. */
    @Test
    fun `a failed remake is continued without making the other scenes`() {
        useScenes(3)
        val second = screen.remake(1, first)
        jdbc.putJob(sceneAssetJobId(second.id, mine.scenes[1], SceneStep.IMAGE, 1), "FAILED/SCENE_GENERATION_FAILED")
        assertEquals(second.id, screen.accept().id)
        assertEquals(
            mapOf(
                "1:IMAGE1" to "FAILED", "1:IMAGE2" to "READY", "1:VIDEO1<1:IMAGE1" to "CANCELLED", "1:VIDEO2<1:IMAGE2" to WAITING,
                "RENDER1<1:VIDEO1" to "CANCELLED", "RENDER2<1:VIDEO2" to WAITING,
            ),
            jdbc.sceneJobs(mine, second),
        )
        assertEquals(listOf(first.id, null, first.id), makers(second))
        // 진행하는 동안 다시 눌러도 그대로다
        val rows = jdbc.sceneJobs(mine, second)
        screen.accept()
        assertEquals(rows, jdbc.sceneJobs(mine, second))
    }

    /** 이전 worker 는 다시 쓰는 장면에 영상이 없다고 합성을 끝낸다. 상태를 옮긴 것도 되돌린다. */
    @Test
    fun `a render refused by an old worker is continued by the first review`() {
        useScenes(3)
        val second = screen.remake(0, first)
        for (step in SceneStep.entries) {
            mine.generate(second, mine.scenes[0], step = step)
            jdbc.putJob(sceneAssetJobId(second.id, mine.scenes[0], step, 1), "SUCCEEDED")
        }
        jdbc.putJob(RenderJob(second.id, 1).id, "FAILED/TIMELINE_REJECTED")
        assertEquals(second.id, screen.accept().id)
        assertEquals(
            mapOf(
                "0:IMAGE1" to "SUCCEEDED", "0:VIDEO1<0:IMAGE1" to "SUCCEEDED", "RENDER1<0:VIDEO1" to "FAILED", "RENDER2" to "READY",
            ),
            jdbc.sceneJobs(mine, second),
        )
        assertEquals(listOf(second.id, first.id, first.id), makers(second))
        assertEquals("RENDER_READY", state())
    }

    /** 새 줄 계획은 아직 듣지 않은 음성이다. 바뀌지 않은 장면은 앞 완성본과 같아야 한다. */
    @Test
    fun `the voices of the first confirmation stay after the dictionary changes`() {
        val track = productions.findNarrationTrack(first)
        narration.pronounce("문장" to "문짱")
        val next = narration.plan(mine.revision.id).also { narration.speak(it, durationMs = 9_000) }
        assertNotEquals(track, next.id)
        val second = screen.remake(0, first)
        assertEquals(track, productions.findNarrationTrack(second))
        assertEquals(target(first), target(second))
        val lengths = jdbc.sql("SELECT input ->> 'sceneMs' FROM jobs WHERE channel_id = ? AND type = 'SCENE_ASSET' AND input ->> 'sceneId' = ?")
            .params(channel, "${mine.scenes[0]}").query(String::class.java).list()
        assertEquals(4 to 1, lengths.size to lengths.toSet().size)
    }

    @ParameterizedTest
    @EnumSource(ContentState::class)
    fun `a scene is made again only while a finished video waits, is approved or is rejected`(state: ContentState) {
        jdbc.setContentState(mine.content, state)
        if (state in setOf(ContentState.ASSETS_PENDING, ContentState.REVIEW_REQUIRED, ContentState.APPROVED)) {
            assertEquals(state.name, audited(screen.remake(0, first))["previousState"])
            assertEquals("RENDER_READY", state())
        } else {
            assertRefused(409, "CONTENT_STATE_CONFLICT") { screen.send(0, first) }
        }
    }

    @ParameterizedTest
    @EnumSource(Change::class)
    fun `a production that ended is not remade`(change: Change) {
        change.apply(this)
        jdbc.setContentState(mine.content, ContentState.REVIEW_REQUIRED)
        assertRefused(409, "APPROVAL_STALE") { screen.send(0, first) }
    }

    @Test
    fun `only the current production of the content is remade`() {
        val (other, otherScreen) = first to screen
        val (old, oldContent) = channel to mine.content
        useScenes(2)
        assertRefused(409, "APPROVAL_STALE") { screen.send(0, other) }
        assertRefused(409, "APPROVAL_STALE") { screen.send(body(production = UUID.randomUUID())) }
        val second = screen.remake(0, first)
        assertRefused(409, "APPROVAL_STALE") { screen.send(1, first) }
        screen.finish(second)
        // 앞 완성본을 보고 고른 것은 새 완성본이 나온 뒤에도 받지 않는다
        assertRefused(409, "APPROVAL_STALE") { screen.send(1, first) }
        assertEquals(1, jdbc.count("productions WHERE content_id = ?", oldContent))
        assertEquals(0, jdbc.count("scene_reuses WHERE channel_id = ?", old))
        otherScreen.remake(0, other)
    }

    /** 다른 곳에 정말 있는 것인지 답으로 알 수 없어야 한다. */
    @Test
    fun `what belongs to another content is answered like what does not exist`() {
        val (foreignScene, foreignProduction) = mine.scenes[0] to first.id
        useScenes(2)
        val sibling = ReviewedProduction(beans, actor, channel, voiceChecked = false)
        narration.speak(narration.plan(sibling.revision.id))
        val siblingProduction = sibling.start().id
        fun answers(status: Int, code: String, vararg paths: String, bodies: List<Map<String, Any>>) =
            bodies.map { body -> errorWithoutTraceId(assertRefused(status, code, *paths) { screen.send(body) }) }.toSet().size

        val sceneIds = listOf(UUID.randomUUID(), foreignScene, sibling.scenes[0])
        assertEquals(1, answers(422, "UNPROCESSABLE_REQUEST", "/sceneId", bodies = sceneIds.map { body(scene = it) }))
        val productionIds = listOf(UUID.randomUUID(), foreignProduction, siblingProduction)
        assertEquals(1, answers(409, "APPROVAL_STALE", bodies = productionIds.map { body(production = it) }))
    }

    /** 확인한 뒤 영상을 바꿨다가 되돌리면 제작은 유효하지만 합성하던 것은 버렸다. */
    @Test
    fun `a production without a finished video is not remade`() {
        val second = screen.remake(0, first)
        assertRefused(409, "CONTENT_STATE_CONFLICT") { screen.send(0, second) }
        jdbc.setContentState(mine.content, ContentState.ASSETS_PENDING)
        val refused = assertRefused(409, "CONTENT_STATE_CONFLICT") { screen.send(0, second) }
        assertTrue("완성본이 없어" in refused.body(), refused.body())
    }

    @Test
    fun `only a scene made by the app is remade`() {
        val unknown = assertRefused(422, "UNPROCESSABLE_REQUEST", "/sceneId") { screen.send(body(scene = UUID.randomUUID())) }
        assertTrue("이 제작의 장면이 아닙니다" in unknown.body(), unknown.body())
        val linked = assertRefused(422, "UNPROCESSABLE_REQUEST", "/scenes/2") { screen.send(1, first) }
        assertTrue("영상을 바꿔 연결한 뒤 1차 확인" in linked.body(), linked.body())

        // 장면 영상의 목소리를 쓰는 제작에는 앱이 만든 장면이 없다
        channel = jdbc.addChannel().also { jdbc.addMember(it, owner, "OWNER") }
        mine = ReviewedProduction(beans, actor, channel)
        screen = SceneRemakeScreen(beans, port, mine, session)
        first = screen.accept()
        screen.finish(first)
        val clips = assertRefused(422, "UNPROCESSABLE_REQUEST", "/scenes/1") { screen.send(0, first) }
        assertTrue("영상을 바꿔 연결한 뒤 1차 확인" in clips.body(), clips.body())
    }

    /** 다시 쓸 파일은 지금 그대로 배치해 본다. 고른 장면의 앞 파일은 버리므로 보지 않는다. */
    @Test
    fun `a file that can no longer be used is found before anything is bought`() {
        fun change(asset: UUID, set: String) = transactions.rewriteAssets(jdbc, listOf(asset), set)
        change(videos[0], "duration_ms = 100")
        change(videos[2], "duration_ms = 100")
        val short = assertRefused(422, "UNPROCESSABLE_REQUEST", "/scenes/3") { screen.send(0, first) }
        assertTrue("짧습니다" in short.body(), short.body())
        change(videos[2], "duration_ms = 8000, status = 'EXPIRED', ready_at = NULL")
        assertRefused(422, "UNPROCESSABLE_REQUEST", "/scenes/3") { screen.send(0, first) }
        // 고른 장면이면 새로 만든다
        change(videos[0], "duration_ms = 8000")
        screen.remake(2, first)
    }

    @Test
    fun `nothing is accepted while the environment or a person has stopped it`() {
        startApi("FIRST_REVIEW_ACCEPT=", "FIRST_REVIEW_GENERATE=true") { api ->
            assertRefused(409, "JOB_STATE_CONFLICT") { screen.send(0, first, port = api.apiPort) }
        }
        startApi("FIRST_REVIEW_ACCEPT=true", "FIRST_REVIEW_GENERATE=") { api ->
            val refused = assertRefused(422, "UNPROCESSABLE_REQUEST", "/scenes/1") { screen.send(0, first, port = api.apiPort) }
            assertTrue("지금 장면 영상을 만들지 않습니다" in refused.body(), refused.body())
        }
        for (pause in listOf(ProductionPause.Channel(channel), ProductionPause.Provider("FAKE"))) {
            pauses.change(pause, true)
            try {
                assertRefused(409, "JOB_STATE_CONFLICT") { screen.send(0, first) }
            } finally {
                pauses.change(pause, false)
            }
        }
        jdbc.sql("UPDATE provider_accounts SET enabled = false WHERE id = ?").param(account.id).update()
        assertRefused(422, "UNPROCESSABLE_REQUEST", "/providerAccount") { screen.send(0, first) }
        jdbc.sql("UPDATE provider_accounts SET enabled = true WHERE id = ?").param(account.id).update()
        screen.remake(0, first)
    }

    @ParameterizedTest
    @ValueSource(strings = ["contents", "channels"])
    fun `an archived content is not remade`(table: String) {
        jdbc.sql("UPDATE $table SET archived_at = now() WHERE id = ?").param(if (table == "contents") mine.content else channel).update()
        assertRefused(409, "CONTENT_STATE_CONFLICT") { screen.send(0, first) }
    }

    @Test
    fun `the request needs both fields of the shape and a key`() {
        for (field in listOf("productionId", "sceneId")) {
            assertRefused(400, "VALIDATION_FAILED", "/$field") { screen.send(body() - field) }
            assertRefused(400, "VALIDATION_FAILED", "/$field") { screen.send(body() + (field to "1")) }
        }
        assertRefused(400, "VALIDATION_FAILED", "/other") { screen.send(body() + ("other" to 1)) }
        assertRefused(400, "VALIDATION_FAILED", "Idempotency-Key") { screen.send(body(), key = "") }
        assertError(404, "RESOURCE_NOT_FOUND", screen.send(body(), content = UUID.randomUUID()))
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema("SceneRemakeRequest"), Contracts.json.valueToTree(body())))
    }

    /** 1차 확인과 같은 권한이다. 권한은 처음 누를 때가 아니라 적을 때 본다. */
    @Test
    fun `only the people who confirm the first review remake a scene`() {
        val stranger = jdbc.addUser(passwords).also { jdbc.addMember(jdbc.addChannel(), it, "OWNER") }.openSession(port)
        assertRefused(404, "RESOURCE_NOT_FOUND") { screen.send(0, first, session = stranger) }
        for (role in listOf("VIEWER", "EDITOR")) {
            val member = jdbc.addUser(passwords).also { jdbc.addMember(channel, it, role) }.openSession(port)
            assertRefused(403, "CHANNEL_ACCESS_DENIED") { screen.send(0, first, session = member) }
        }
        val reviewer = jdbc.addUser(passwords).also { jdbc.addMember(channel, it, "REVIEWER") }
        val (member, key) = reviewer.openSession(port) to randomKey()
        fun role(name: String) =
            jdbc.sql("UPDATE channel_members SET role = ? WHERE channel_id = ? AND user_id = ?").params(name, channel, reviewer.id).update()
        val waited = jdbc.whileLocked(mine.content) { waiting ->
            CompletableFuture.supplyAsync { screen.send(0, first, key, member) }.also {
                waiting(1)
                role("EDITOR")
            }
        }.join()
        assertError(403, "CHANNEL_ACCESS_DENIED", waited)
        role("REVIEWER")
        assertEquals(202, screen.send(0, first, key, member).statusCode())
        role("EDITOR")
        assertRefused(403, "CHANNEL_ACCESS_DENIED") { screen.send(0, first, key, member) }
    }

    @Test
    fun `sending the same request again changes nothing`() {
        val key = randomKey()
        val answer = screen.send(0, first, key)
        assertEquals(202, answer.statusCode(), answer.body())
        val before = jdbc.channelRows(channel)
        assertEquals(answer.body(), screen.send(0, first, key).body())
        assertError(409, "IDEMPOTENCY_CONFLICT", screen.send(2, first, key))
        assertError(409, "APPROVAL_STALE", screen.send(0, first))
        assertEquals(before, jdbc.channelRows(channel))
    }

    /** 두 번 누르기와, 다른 장면을 함께 고른 두 사람. 먼저 온 것이 지금 제작을 바꾼다. */
    @ParameterizedTest
    @ValueSource(ints = [0, 2])
    fun `requests sent together start one production`(other: Int) {
        val answers = jdbc.whileLocked(mine.content) { waiting ->
            val sent = listOf(0, other).map { CompletableFuture.supplyAsync { screen.send(it, first) } }
            waiting(sent.size)
            sent
        }.map { it.join() }
        assertEquals(listOf(202, 409), answers.map { it.statusCode() }.sorted(), "${answers.map { it.body() }}")
        assertError(409, "APPROVAL_STALE", answers.single { it.statusCode() == 409 })
        assertEquals(2, jdbc.count("productions WHERE content_id = ?", mine.content))
        assertEquals(1, jdbc.count("scene_reuses WHERE channel_id = ?", channel))
    }

    @Test
    fun `the same key sent together starts one production`() {
        val key = randomKey()
        val answers = concurrently(4) { screen.send(0, first, key) }
        assertEquals(setOf(202), answers.map { it.statusCode() }.toSet(), "${answers.map { it.body() }}")
        assertEquals(1, answers.map { it.body() }.toSet().size)
        assertEquals(2, jdbc.count("productions WHERE content_id = ?", mine.content))
    }

    @ParameterizedTest
    @ValueSource(strings = ["approvals", "productions", "scene_reuses", "jobs", "outbox_events", "audit_log", "idempotent_requests"])
    fun `a failed write leaves nothing and the key can be reused`(table: String) {
        val key = randomKey()
        val before = jdbc.channelRows(channel)
        jdbc.whileFailing("INSERT", table, "NEW.channel_id = '$channel'") {
            assertError(500, "INTERNAL_ERROR", screen.send(0, first, key))
        }
        assertEquals(before, jdbc.channelRows(channel))
        assertEquals(202, screen.send(0, first, key).statusCode())
    }

    /** 영구 삭제가 쓰는 확인이다. 앞 완성본에만 든 파일도, 새 제작이 다시 쓰는 파일도 지울 수 없다. */
    @Test
    fun `the files of the production before it cannot be deleted`() {
        val shown = screen.finish(screen.remake(0, first))
        for (file in listOf(videos[0], videos[2], shown[0])) {
            val usage = checkNotNull(transactions.execute { retention.recheck(actor, channel, file) })
            assertEquals(false, usage.eligibleForDeletion)
            assertTrue(AssetReferenceKind.SCENE_ASSET in usage.references.map { it.kind }, "${usage.references.map { it.kind }}")
        }
    }

    private fun body(production: UUID = first.id, scene: UUID = mine.scenes[0]): Map<String, Any> =
        mapOf("productionId" to production, "sceneId" to scene)

    /** 거절하고 아무것도 적지 않는다. */
    private fun assertRefused(status: Int, code: String, vararg paths: String, send: () -> HttpResponse<String>): HttpResponse<String> {
        val before = jdbc.channelRows(channel)
        val refused = send()
        assertError(status, code, refused, *paths)
        assertEquals(before, jdbc.channelRows(channel))
        return refused
    }

    private fun state(): String = jdbc.sql("SELECT state FROM contents WHERE id = ?").param(mine.content).query(String::class.java).single()

    /** 제작 승인이 묶인 대상과 해시. */
    private fun target(production: Production): Map<String, Any?> =
        jdbc.sql("SELECT subject_id, subject_version, subject_hash, decision FROM approvals WHERE id = ?")
            .param(production.approvals.production).query().singleRow()

    /** 접수가 남긴 감사 기록의 값. */
    private fun audited(production: Production): Map<String, String> {
        val details = jdbc.sql(
            """
            SELECT safe_details::text FROM audit_log
            WHERE entity_type = 'PRODUCTION' AND entity_id = ? AND actor_id = ? AND action = 'SCENE_REMAKE_ACCEPTED'
            """,
        ).params(production.id, owner.id).query(String::class.java).single()
        return Contracts.json.readTree(details).properties().associate { it.key to it.value.asString() }
    }

    private fun renderOf(production: Production): UUID =
        jdbc.sql("SELECT job_id FROM renders WHERE production_id = ?").param(production.id).query(UUID::class.java).single()

    /** [production] 에 쓸 영상을 처음 만든 제작. 장면 순서이고 아직 없으면 null. */
    private fun makers(production: Production): List<UUID?> {
        val files = productions.findGeneratedVideos(production)
        return mine.scenes.map { scene ->
            files[scene]?.let { jdbc.sql("SELECT production_id FROM scene_assets WHERE asset_id = ?").param(it).query(UUID::class.java).single() }
        }
    }

    private companion object {
        const val WAITING = "WAITING_DEPENDENCY"
    }
}
