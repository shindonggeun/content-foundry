package foundry.domainlayer.render.adapter.`in`.kafka

import foundry.domainlayer.auth.adapter.out.security.BcryptPasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.provider.adapter.out.fake.FakeProvider
import foundry.domainlayer.provider.domain.model.Capability
import foundry.domainlayer.provider.domain.model.UsageUnit
import foundry.domainlayer.storage.domain.model.FinalKey
import foundry.support.AppNarration
import foundry.support.Contracts
import foundry.support.FakeRenderer
import foundry.support.FinalVideoScreen
import foundry.support.KafkaEnv
import foundry.support.NARRATION_WAV
import foundry.support.ReviewedProduction
import foundry.support.TestAccount
import foundry.support.TestMinio
import foundry.support.TestSession
import foundry.support.TestUser
import foundry.support.Workflow
import foundry.support.WorkflowTest
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.apiPort
import foundry.support.count
import foundry.support.eventually
import foundry.support.json
import foundry.support.randomKey
import foundry.support.request
import foundry.support.scenePromptDraft
import foundry.support.setRights
import foundry.support.startRole
import foundry.support.startWorkflowApi
import foundry.support.toFirstApproval
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.ConfigurableApplicationContext
import tools.jackson.databind.JsonNode
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

/**
 * P3-46. API, orchestrator, worker 를 따로 띄워 1차 확인의 접수부터 완성본과 2차 확인까지 잇는다. 실행기는 `scripts/render-job.mjs` 를 부르는 자리에
 * [FakeRenderer] 를 둔다. 멈춘 지점마다의 동작은 FinalRenderHandlerTest 가 본다.
 */
@WorkflowTest
class FirstReviewToVideoTest @Autowired constructor(private val workflow: Workflow, private val beans: BeanFactory) {
    @TempDir
    lateinit var root: Path

    private val env = KafkaEnv(
        "job.discovery.v1", "job.asset.v1", "job.render.v1", "workflow.events.v1", "workflow.notifications.v1",
    )
    private val storage = TestMinio.storage()
    private lateinit var reviewed: ReviewedProduction
    private lateinit var user: TestUser
    private val actor get() = Actor(user.id, user.loginId, admin = false)

    @BeforeEach
    fun review() {
        workflow.reset()
        user = workflow.jdbc.addUser(BcryptPasswordHasher()).also { workflow.jdbc.addMember(workflow.channel, it, "OWNER") }
        reviewed = ReviewedProduction(beans, actor, workflow.channel)
        reviewed.clips.forEach { upload(it, "mp4", "video/mp4", ReviewedProduction.CLIP) }
    }

    /** worker 하나가 렌더하다 죽는다. 회수된 작업을 다음 worker 가 이어 완성본은 하나다. */
    @Test
    fun `one confirmation becomes a playable video even if a worker dies while rendering`() = startWorkflowApi("FIRST_REVIEW_ACCEPT=true", *TestMinio.settings.toTypedArray()) { api ->
        val session = user.openSession(api.apiPort)
        val job = accept(api, session)
        startRole(env, "orchestrator", *FAST).use {
            startWorker("await new Promise(() => setInterval(() => {}, 1000))").use {
                eventually { workflow.jdbc.count("contents WHERE id = ? AND state = 'RENDERING'", reviewed.content) == 1 }
            }
            val expired = "UPDATE jobs SET lease_until = now() - interval '1 second' WHERE id = ? AND status = 'RUNNING'"
            assertEquals(1, workflow.jdbc.sql(expired).param(job).update())
            startWorker(fakeRender()).use { eventually { status(api, session, job) == "SUCCEEDED" } }
            eventually { reviewAlerts(api, session) == listOf("${reviewed.content}") }
        }
        val content = get(api, session, "/api/v1/contents/${reviewed.content}")
        assertEquals("REVIEW_REQUIRED", content["state"].asString())
        val video = workflow.jdbc.sql(
            "SELECT r.asset_id FROM renders r JOIN productions p ON p.id = r.production_id WHERE p.content_id = ? AND r.job_id = ?",
        ).params(reviewed.content, job).query(UUID::class.java).single()
        assertEquals("READY", get(api, session, "/api/v1/assets/$video")["status"].asString())
        val stored = storage.open(FinalKey(workflow.channel, video, "mp4")).use { it.readAllBytes() }
        assertEquals("ftyp", stored.decodeToString(4, 8))
        assertEquals(2, workflow.jdbc.count("job_attempts WHERE job_id = ?", job))
        // 채널에 음원이 없어 목소리만으로 만들고 이유를 남긴다
        assertEquals(1, workflow.jdbc.count("renders WHERE asset_id = ? AND check_record ->> 'music' = 'NO_USABLE_TRACK'", video))
        approve(api, session, video)
    }

    /** P3-56. 합성이 남긴 기록 그대로 2차 확인까지 간다. 장면 영상의 권리를 확인하는 API 는 아직 없어 SQL 로 적는다. */
    private fun approve(api: ConfigurableApplicationContext, session: TestSession, video: UUID) {
        val screen = FinalVideoScreen(api.apiPort, workflow.jdbc, reviewed, session)
        val review = screen.read()
        assertEquals("$video", review["video"]["assetId"].asString())
        assertEquals(listOf(1, 2), review["problems"].values().map { it["sceneNo"].asInt() })
        reviewed.clips.forEach { workflow.jdbc.setRights(it, "CLEARED") }
        screen.decide().json("Approval", 201)
        assertEquals("APPROVED", get(api, session, "/api/v1/contents/${reviewed.content}")["state"].asString())
    }

    /** 앱이 만든 음성. 접수한 뒤에 발음 사전을 고치고 음성을 새로 만들어도 확인한 음성이 들어간다(P3-57). */
    @Test
    fun `the voices the person confirmed end up in the video`() = startWorkflowApi("FIRST_REVIEW_ACCEPT=true", *TestMinio.settings.toTypedArray()) { api ->
        val narration = AppNarration(beans, actor, workflow.channel)
        reviewed = ReviewedProduction(beans, actor, workflow.channel, voiceChecked = false)
        reviewed.clips.forEach { upload(it, "mp4", "video/mp4", ReviewedProduction.CLIP) }
        val voices = narration.speak(narration.plan(reviewed.revision.id))
        voices.forEach { upload(it, "wav", "audio/wav", NARRATION_WAV) }

        val session = user.openSession(api.apiPort)
        val job = accept(api, session)
        narration.pronounce("케이블" to "해저 전선")
        narration.speak(narration.plan(reviewed.revision.id))
        startRole(env, "orchestrator", *FAST).use {
            startWorker(fakeRender()).use { eventually { status(api, session, job) == "SUCCEEDED" } }
        }
        assertEquals("REVIEW_REQUIRED", get(api, session, "/api/v1/contents/${reviewed.content}")["state"].asString())
        assertEquals((reviewed.clips + voices).toSet(), inputs(job))

        // 2차 확인도 새 음성이 아니라 확인한 음성을 찾아 시험용이라고 막는다(P3-56)
        reviewed.clips.forEach { workflow.jdbc.setRights(it, "CLEARED") }
        val problems = FinalVideoScreen(api.apiPort, workflow.jdbc, reviewed, session).problems()
        assertEquals(listOf(null, 1, 2), problems.map { problem -> problem["sceneNo"].takeUnless { it.isNull }?.asInt() })
        assertEquals(2, problems.count { "앱이 시험용으로 만든 음성" in it["reason"].asString() })
    }

    /**
     * 연결한 영상이 없는 장면은 앱이 그림과 영상을 만들어 넣는다(P3-58). 그림, 영상, 합성은 앞의 것이 끝나야 시작하고, 장면을 만드는
     * worker 와 합성하는 worker 가 따로 있어도 된다.
     */
    @Test
    fun `scenes without a video are made and end up in the video`() = startWorkflowApi(
        "FIRST_REVIEW_ACCEPT=true", "FIRST_REVIEW_GENERATE=true", *TestMinio.settings.toTypedArray(),
    ) { api ->
        val account = TestAccount(workflow.jdbc, model = "fake").apply {
            leaveAlone()
            price(UsageUnit.SECONDS, capability = Capability.VIDEO)
            listOf(UsageUnit.IMAGES, UsageUnit.SECONDS).forEach { pool("100", unit = it, at = Instant.now()) }
        }
        val narration = AppNarration(beans, actor, workflow.channel)
        reviewed = ReviewedProduction(beans, actor, workflow.channel, scenePromptDraft(), voiceChecked = false)
        reviewed.unlink(reviewed.scenes[1])
        val linked = reviewed.clips[0].also { upload(it, "mp4", "video/mp4", ReviewedProduction.CLIP) }
        val voices = narration.speak(narration.plan(reviewed.revision.id))
        voices.forEach { upload(it, "wav", "audio/wav", NARRATION_WAV) }

        val session = user.openSession(api.apiPort)
        val job = accept(api, session)
        assertEquals("WAITING_DEPENDENCY", status(api, session, job))
        startRole(env, "orchestrator", *FAST).use {
            startWorker(fakeRender(), "--WORKER_TYPES=RENDER_FINAL").use {
                startRole(env, "worker", *STORAGE, "--WORKER_TYPES=SCENE_ASSET", provider = FakeProvider()).use {
                    eventually { status(api, session, job) == "SUCCEEDED" }
                }
            }
        }
        assertEquals("REVIEW_REQUIRED", get(api, session, "/api/v1/contents/${reviewed.content}")["state"].asString())
        val made = made(job, reviewed.scenes[1]).single()
        assertEquals((voices + linked + made).toSet(), inputs(job))
        assertEquals(listOf("SETTLED", "SETTLED"), account.states())
        assertEquals(3, workflow.jdbc.count("job_attempts a JOIN jobs j ON j.id = a.job_id WHERE j.channel_id = ?", workflow.channel))

        // 2차 확인은 만든 영상을 그 장면의 것으로 찾는다. 반려하면 새 제작이 그 장면을 다시 만든다(P3-56)
        val screen = FinalVideoScreen(api.apiPort, workflow.jdbc, reviewed, session)
        val problem = screen.problems().single { "앱이 시험용으로 만든 장면 영상" in it["reason"].asString() }
        assertEquals(2, problem["sceneNo"].asInt())
        assertTrue(screen.problems().none { "바뀌었습니다" in it["reason"].asString() })
        screen.decide(screen.see("REJECT")).json("Approval", 201)
        val again = accept(api, session)
        assertNotEquals(job, again)
        assertEquals("WAITING_DEPENDENCY", status(api, session, again))
        assertEquals(4, workflow.jdbc.count("jobs WHERE channel_id = ? AND type = 'SCENE_ASSET'", workflow.channel))
    }

    /** 완성본에서 고른 장면만 다시 만든다(P3-64). 고르지 않은 장면은 새로 사지 않고 앞 완성본의 파일이 그대로 들어간다. */
    @Test
    fun `a scene chosen from the video is made again and the other keeps its file`() = startWorkflowApi(
        "FIRST_REVIEW_ACCEPT=true", "FIRST_REVIEW_GENERATE=true", *TestMinio.settings.toTypedArray(),
    ) { api ->
        val account = TestAccount(workflow.jdbc, model = "fake").apply {
            leaveAlone()
            price(UsageUnit.SECONDS, capability = Capability.VIDEO)
            listOf(UsageUnit.IMAGES, UsageUnit.SECONDS).forEach { pool("100", unit = it, at = Instant.now()) }
        }
        val narration = AppNarration(beans, actor, workflow.channel)
        reviewed = ReviewedProduction(beans, actor, workflow.channel, scenePromptDraft(), voiceChecked = false)
        reviewed.scenes.forEach(reviewed::unlink)
        val voices = narration.speak(narration.plan(reviewed.revision.id)).toSet()
        voices.forEach { upload(it, "wav", "audio/wav", NARRATION_WAV) }

        val session = user.openSession(api.apiPort)
        val first = accept(api, session)
        val screen = FinalVideoScreen(api.apiPort, workflow.jdbc, reviewed, session)
        startRole(env, "orchestrator", *FAST).use {
            startWorker(fakeRender(), "--WORKER_TYPES=RENDER_FINAL").use {
                startRole(env, "worker", *STORAGE, "--WORKER_TYPES=SCENE_ASSET", provider = FakeProvider()).use {
                    eventually { status(api, session, first) == "SUCCEEDED" }
                    val seen = screen.read()["video"]
                    val response = request(
                        api.apiPort, "POST", "/api/v1/contents/${reviewed.content}/scene-remakes", *session.headers, "Idempotency-Key", randomKey(),
                        body = """{"productionId":"${seen["productionId"].asString()}","sceneId":"${reviewed.scenes[1]}"}""",
                    ).json("AcceptedProduction", 202)
                    val second = UUID.fromString(response["jobId"].asString())
                    eventually { status(api, session, second) == "SUCCEEDED" }

                    val (kept, replaced) = reviewed.scenes.map { made(first, it).single() }
                    assertEquals(emptyList<UUID>(), made(second, reviewed.scenes[0]))
                    val renewed = made(second, reviewed.scenes[1]).single()
                    assertNotEquals(replaced, renewed)
                    assertEquals(voices + kept + replaced, inputs(first))
                    assertEquals(voices + kept + renewed, inputs(second))
                    val video = screen.read()["video"]
                    assertEquals("$second" to 2, renderJob(video["renderId"].asString()) to video["productionNo"].asInt())
                    assertNotEquals(seen["assetId"], video["assetId"])
                }
            }
        }
        assertEquals("REVIEW_REQUIRED", get(api, session, "/api/v1/contents/${reviewed.content}")["state"].asString())
        // 처음의 두 장면과 고른 장면의 그림과 영상만 샀다
        assertEquals(List(6) { "SETTLED" }, account.states())
        // 다시 쓴 장면도 만든 장면과 똑같이 시험용이라고 막는다
        val problems = screen.problems().filter { "앱이 시험용으로 만든 장면 영상" in it["reason"].asString() }
        assertEquals(listOf(1, 2), problems.map { it["sceneNo"].asInt() })
        assertTrue(screen.problems().none { "바뀌었습니다" in it["reason"].asString() })
    }

    /** 합성 작업 [job] 의 제작이 그 장면에 만든 영상. */
    private fun made(job: UUID, scene: UUID): List<UUID> = workflow.jdbc.sql(
        """
        SELECT a.asset_id FROM scene_assets a JOIN renders r ON r.production_id = a.production_id
        WHERE r.job_id = ? AND a.scene_id = ? AND a.step = 'VIDEO'
        """,
    ).params(job, scene).query(UUID::class.java).list().filterNotNull()

    private fun renderJob(render: String): String =
        "${workflow.jdbc.sql("SELECT job_id FROM renders WHERE id = ?::uuid").param(render).query(UUID::class.java).single()}"

    /** 완성본에 넣은 파일. */
    private fun inputs(job: UUID): Set<UUID> = workflow.jdbc.sql(
        "SELECT (input ->> 'id')::uuid FROM renders r, jsonb_array_elements(r.check_record -> 'inputs') input WHERE r.job_id = ?",
    ).param(job).query(UUID::class.java).list().filterNotNull().toSet()

    private fun upload(asset: UUID, extension: String, mediaType: String, bytes: ByteArray) = storage.putIfAbsent(
        FinalKey(workflow.channel, asset, extension), bytes.inputStream(), bytes.size.toLong(), mediaType, Duration.ofSeconds(10),
    )

    private fun accept(api: ConfigurableApplicationContext, session: TestSession): UUID {
        val path = "/api/v1/contents/${reviewed.content}"
        val body = get(api, session, "$path/first-review").toFirstApproval()
        val response = request(
            api.apiPort, "POST", "$path/first-approvals", *session.headers, "Idempotency-Key", randomKey(),
            body = Contracts.json.writeValueAsString(body),
        )
        assertEquals(202, response.statusCode(), response.body())
        return UUID.fromString(Contracts.json.readTree(response.body())["jobId"].asString())
    }

    /** 알림함에 온 2차 확인 요청이 가리키는 콘텐츠. */
    private fun reviewAlerts(api: ConfigurableApplicationContext, session: TestSession) = get(api, session, "/api/v1/notifications")["items"]
        .filter { it["kind"].asString() == "SECOND_REVIEW_READY" }.map { it["subjectId"].asString() }

    private fun status(api: ConfigurableApplicationContext, session: TestSession, job: UUID) =
        get(api, session, "/api/v1/jobs/$job")["status"].asString()

    private fun get(api: ConfigurableApplicationContext, session: TestSession, path: String): JsonNode =
        request(api.apiPort, "GET", path, *session.headers).let {
            assertEquals(200, it.statusCode(), it.body())
            Contracts.json.readTree(it.body())
        }

    /** [script] 를 실행기로 쓰는 worker. */
    private fun startWorker(script: String, vararg args: String): ConfigurableApplicationContext {
        val workerDir = root.resolve("worker-${UUID.randomUUID()}").toAbsolutePath()
        workerDir.resolve("scripts").createDirectories().resolve("render-job.mjs").writeText(script)
        return startRole(
            env, "worker", *STORAGE, "--RENDER_WORKER_DIR=$workerDir", "--RENDER_WORK_ROOT=${root.resolve("jobs").toAbsolutePath()}",
            "--foundry.worker.heartbeat-interval=200ms", *args,
        )
    }

    private fun fakeRender(): String {
        val command = Contracts.json.writeValueAsString(FakeRenderer.settings(root).command)
        return """
            import { spawnSync } from 'node:child_process';
            const [java, ...options] = $command;
            process.exit(spawnSync(java, [...options, ...process.argv.slice(2)], { stdio: 'inherit' }).status ?? 1);
        """.trimIndent()
    }

    private companion object {
        val FAST = arrayOf("--foundry.relay.poll-interval=100ms", "--foundry.recovery.poll-interval=100ms")
        val STORAGE by lazy { TestMinio.settings.map { "--$it" }.toTypedArray() }
    }
}
