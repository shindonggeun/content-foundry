package foundry.domainlayer.production.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.budget.application.service.BudgetLedger
import foundry.domainlayer.budget.application.service.Reservation
import foundry.domainlayer.budget.domain.model.ReserveCommand
import foundry.domainlayer.content.application.service.ScriptApprovals
import foundry.domainlayer.content.domain.model.ContentState
import foundry.domainlayer.content.domain.model.RevisionDraft
import foundry.domainlayer.content.domain.model.SceneDraft
import foundry.domainlayer.job.application.port.out.InboxStore
import foundry.domainlayer.job.application.port.out.JobStore
import foundry.domainlayer.job.application.port.out.ProductionPauseStore
import foundry.domainlayer.job.application.service.JobAcceptance
import foundry.domainlayer.job.domain.model.AcceptResult
import foundry.domainlayer.job.domain.model.JobCommand
import foundry.domainlayer.job.domain.model.JobType
import foundry.domainlayer.job.domain.model.ProductionPause
import foundry.domainlayer.production.domain.model.Production
import foundry.domainlayer.production.domain.model.RenderJob
import foundry.domainlayer.production.domain.model.SceneStep
import foundry.domainlayer.production.domain.model.SceneStep.IMAGE
import foundry.domainlayer.production.domain.model.SceneStep.VIDEO
import foundry.domainlayer.production.domain.model.sceneAssetJobId
import foundry.domainlayer.provider.domain.model.Capability
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.provider.domain.model.UsageOutcome
import foundry.domainlayer.provider.domain.model.UsageReceipt
import foundry.domainlayer.provider.domain.model.UsageUnit
import foundry.global.hash.stableHash
import foundry.support.AppNarration
import foundry.support.Contracts
import foundry.support.PostgresApiTest
import foundry.support.ReviewedProduction
import foundry.support.TestAccount
import foundry.support.addChannel
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.apiPort
import foundry.support.assertError
import foundry.support.concurrently
import foundry.support.count
import foundry.support.json
import foundry.support.randomKey
import foundry.support.request
import foundry.support.scenePromptDraft
import foundry.support.setContentState
import foundry.support.startApi
import foundry.support.toFirstApproval
import foundry.support.withScene
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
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
import tools.jackson.databind.JsonNode
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** P3-58, P3-55. 영상을 연결하지 않은 장면을 앱이 만드는 접수와 그 진행의 조회. 접수한 작업의 실행과 완성본은 FirstReviewToVideoTest 가 본다. */
@PostgresApiTest
@TestPropertySource(properties = ["foundry.first-review.generate=true"])
class SceneIntakePostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val productions: Productions,
    private val ledger: BudgetLedger,
    private val pauses: ProductionPauseStore,
    private val beans: BeanFactory,
    private val transactions: TransactionTemplate,
    passwords: PasswordHasher,
) {
    /** 장면마다 한 줄이라 줄 음성의 길이가 곧 장면의 길이다. */
    private val draft = RevisionDraft(
        "제목",
        List(3) { SceneDraft(5000, "문장 ${it + 1}입니다", "문장 ${it + 1}", imagePrompt = "picture ${it + 1}", videoPrompt = "motion ${it + 1}") },
    )
    private val owner = jdbc.addUser(passwords)
    private val actor = Actor(owner.id, owner.loginId, admin = false)
    private val session = owner.openSession(port)
    private lateinit var account: TestAccount
    private lateinit var channel: UUID
    private lateinit var narration: AppNarration
    private lateinit var mine: ReviewedProduction

    @BeforeEach
    fun openAccount() {
        account = TestAccount(jdbc, model = "fake").apply {
            leaveAlone()
            price(UsageUnit.SECONDS, capability = Capability.VIDEO)
            listOf(UsageUnit.IMAGES, UsageUnit.SECONDS).forEach { pool("100", unit = it, at = Instant.now()) }
        }
        useScript(draft)
    }

    /** 앱이 만든 음성을 쓰는 새 채널의 대본. [without] 의 장면은 영상을 연결하지 않는다. */
    private fun useScript(draft: RevisionDraft, without: Set<Int> = emptySet(), voiceMs: Int = 700) {
        channel = jdbc.addChannel().also { jdbc.addMember(it, owner, "OWNER") }
        narration = AppNarration(beans, actor, channel)
        mine = ReviewedProduction(beans, actor, channel, draft, voiceChecked = false)
        without.forEach { mine.unlink(mine.scenes[it]) }
        narration.speak(narration.plan(mine.revision.id), durationMs = voiceMs)
    }

    @Test
    fun `one confirmation makes the scenes without a video and the render waits for them`() {
        useScript(draft, without = setOf(0, 2), voiceMs = 6_000)
        val before = everything()
        val review = review()
        // 만들 장면을 확인하기 전에 알 수 있고, 조회는 아무것도 적지 않는다
        assertEquals(listOf(true, false, true) to 0, review["scenes"].values().map { it["willGenerate"].asBoolean() } to review["problems"].size())
        assertEquals(before, everything())

        val accepted = accept()
        assertEquals("WAITING_DEPENDENCY", accepted["jobStatus"].asString())
        val production = production(accepted)
        assertEquals(
            "0:IMAGE1 0:VIDEO1<0:IMAGE1 2:IMAGE1 2:VIDEO1<2:IMAGE1 RENDER1<0:VIDEO1,2:VIDEO1", graph(production).keys.joinToString(" "),
        )
        for (scene in listOf(0, 2)) {
            for (step in SceneStep.entries) {
                val job = jdbc.sql("SELECT * FROM jobs WHERE id = ?").param(id(production, scene, step)).query().singleRow()
                assertEquals(
                    listOf(if (step == IMAGE) "READY" else "WAITING_DEPENDENCY", mine.revision.id, mine.scriptApproval),
                    listOf("status", "revision_id", "script_approval_id").map(job::get),
                )
                // 승인한 5초가 아니라 음성이 정한 길이다
                val expected = mapOf(
                    "productionId" to "${production.id}", "sceneId" to "${mine.scenes[scene]}", "step" to "$step", "round" to "1",
                    "accountId" to "${account.id}", "sceneMs" to "6034", "scriptApprovalId" to "${mine.scriptApproval}",
                )
                assertEquals(expected, Contracts.json.readTree("${job["input"]}").properties().associate { it.key to it.value.asString() })
            }
        }
        // 기다리는 작업에는 아직 명령이 없다
        assertEquals(
            listOf("job.asset.v1", "job.asset.v1"),
            jdbc.sql("SELECT topic_suffix FROM outbox_events WHERE channel_id = ?").param(channel).query(String::class.java).list(),
        )
        assertEquals(ContentState.RENDER_READY.name, jdbc.sql("SELECT state FROM contents WHERE id = ?").param(mine.content).query(String::class.java).single())
        assertNull(mine.findStop(production))
        // 다시 누르면 요청 키만 남는다
        val rows = everything().dropLast(1)
        assertEquals(accepted, accept())
        assertEquals(rows, everything().dropLast(1))
    }

    /** 해시와 유효 판정은 스위치를 모른다. 켜지 않은 worker 도 접수한 제작을 그대로 실행한다. */
    @Test
    fun `without the switch a scene without a video is refused as before`() {
        useScript(draft, without = setOf(1))
        val on = review()
        val before = everything()
        startApi("FIRST_REVIEW_ACCEPT=true") { api ->
            val off = review(api.apiPort)
            assertEquals(listOf(2 to "장면에 연결한 영상이 없습니다"), problems(off))
            assertEquals(emptyList<Any>(), off["scenes"].values().filter { it["willGenerate"].asBoolean() })
            assertEquals(on["production"]["subjectHash"], off["production"]["subjectHash"])
            assertError(422, "UNPROCESSABLE_REQUEST", approve(off.toFirstApproval(), api.apiPort), "/scenes/2")
            assertEquals(before, everything())

            val accepted = accept()
            assertNull(mine.findStop(production(accepted)))
            val current = review(api.apiPort)["currentProduction"]
            assertEquals(accepted["jobId"] to true, current["jobId"] to current["valid"].asBoolean())
        }
    }

    /** 장면 영상의 목소리를 쓰는 제작은 그대로다. 만든 영상에는 소리가 없다. */
    @Test
    fun `a production that uses the voices of its videos still needs every video`() {
        val other = jdbc.addChannel().also { jdbc.addMember(it, owner, "OWNER") }
        mine = ReviewedProduction(beans, actor, other, scenePromptDraft())
        mine.unlink(mine.scenes[0])
        val review = review()
        assertEquals(listOf(1 to "장면에 연결한 영상이 없습니다"), problems(review))
        assertEquals(emptyList<Any>(), review["scenes"].values().filter { it["willGenerate"].asBoolean() })
        assertError(422, "UNPROCESSABLE_REQUEST", approve(review.toFirstApproval()), "/scenes/1")
    }

    /** 문구는 대본에 없을 수 있다. 영상을 연결한 장면의 문구는 보지 않는다. */
    @Test
    fun `a scene to make needs both prompts`() {
        val blank = draft.withScene(0) { copy(imagePrompt = null) }.withScene(1) { copy(imagePrompt = null, videoPrompt = null) }
        useScript(blank.withScene(2) { copy(videoPrompt = null) }, without = setOf(0, 1))
        assertEquals(
            listOf(1 to "장면에 연결한 영상이 없고, 만들 그림 문구도 없습니다", 2 to "장면에 연결한 영상이 없고, 만들 그림과 영상 문구도 없습니다"),
            problems(),
        )
        assertRefused("/scenes/1", "/scenes/2")
    }

    /** 연결한 영상은 음성만큼 길면 된다. */
    @Test
    fun `a scene longer than the provider can make is refused before a picture is bought`() {
        useScript(draft, without = setOf(1), voiceMs = 14_966)
        jdbc.sql("UPDATE assets SET duration_ms = 20000 WHERE id IN (:clips)").param("clips", mine.clips).update()
        assertEquals(emptyList<Any>(), problems())

        useScript(draft, without = setOf(1), voiceMs = 14_967)
        jdbc.sql("UPDATE assets SET duration_ms = 20000 WHERE id IN (:clips)").param("clips", mine.clips).update()
        assertEquals(listOf(2 to "장면 15001ms가 앱이 만들 수 있는 영상 15000ms보다 깁니다. 영상을 연결해야 합니다"), problems())
        assertRefused("/scenes/2")
    }

    /** 계정과 정지는 새로 만들 장면이 있을 때만 본다. */
    @Test
    fun `an account is needed only to make a scene`() {
        useScript(draft, without = setOf(0))
        pauses.change(ProductionPause.Provider("FAKE"), true)
        try {
            assertRefused(status = 409)
        } finally {
            pauses.change(ProductionPause.Provider("FAKE"), false)
        }
        jdbc.sql("UPDATE provider_accounts SET enabled = false WHERE id = ?").param(account.id).update()
        assertRefused("/providerAccount")
        mine.link(mine.scenes[0], voiceChecked = false)
        assertEquals("READY", accept()["jobStatus"].asString())
    }

    @Test
    fun `simultaneous confirmations make each scene once`() {
        useScript(draft, without = setOf(0, 1, 2))
        val body = review().toFirstApproval()
        val accepted = concurrently(3) { approve(body).json("AcceptedProduction", 202) }
        assertEquals(1, accepted.toSet().size)
        assertEquals(7, graph(production(accepted[0])).size)
        assertEquals(7, jdbc.count("jobs WHERE channel_id = ?", channel))
    }

    /**
     * 같은 제작을 다시 누를 때. 첫 차례의 세 작업을 이 상태로 두고, 새로 생긴 작업과 그 의존, 취소된 작업을 본다.
     * [image], [video], [render] 는 `상태` 나 `상태/오류` 다. [paying] 은 그 단계의 작업이 보낸 요청이다. [made] 는 결과가 있는 단계다.
     */
    enum class Again(
        val image: String, val video: String, val render: String, val expected: String, val cancelled: String = "",
        val paying: Pair<SceneStep, Paying>? = null, val made: Set<SceneStep> = emptySet(),
    ) {
        // 기다리는 합성이 스스로 열릴 수 있으면 지금 상태를 그대로 답한다
        PICTURE_READY("READY", WAITING, WAITING, SAME),
        PICTURE_RUNNING("RUNNING", WAITING, WAITING, SAME),
        PICTURE_RETRYING("RETRY_WAIT", WAITING, WAITING, SAME),
        PICTURE_UNKNOWN("NEEDS_RECONCILIATION", WAITING, WAITING, SAME, paying = IMAGE to Paying.OPEN),
        PICTURE_FAILED_OPEN("FAILED/SCENE_UNAVAILABLE", WAITING, WAITING, SAME, paying = IMAGE to Paying.OPEN),
        PICTURE_PAID_AND_LOST("FAILED/SCENE_UNAVAILABLE", WAITING, WAITING, SAME, paying = IMAGE to Paying.PAID),
        CLIP_UNKNOWN("SUCCEEDED", "NEEDS_RECONCILIATION", WAITING, SAME, made = setOf(IMAGE)),
        ALL_MADE("SUCCEEDED", "SUCCEEDED", WAITING, SAME, made = setOf(IMAGE, VIDEO)),
        // 결과를 적고 작업을 끝내기 전에 멈췄다. OWNER 가 다시 내면 사지 않고 끝난다
        CLIP_MADE_STILL_UNKNOWN("SUCCEEDED", "NEEDS_RECONCILIATION", WAITING, SAME, paying = VIDEO to Paying.PAID, made = setOf(IMAGE, VIDEO)),

        // 그림을 새로 만들면 영상과 합성도 새로 만든다
        PICTURE_CANCELLED("CANCELLED", WAITING, WAITING, ALL_NEW, "VIDEO1 RENDER1"),
        PICTURE_REFUSED("FAILED/BUDGET_EXHAUSTED", WAITING, WAITING, ALL_NEW, "VIDEO1 RENDER1"),
        PICTURE_RELEASED("FAILED/PROVIDER_REJECTED", WAITING, WAITING, ALL_NEW, "VIDEO1 RENDER1", paying = IMAGE to Paying.RELEASED),
        PICTURE_FAILED("FAILED/SCENE_GENERATION_FAILED", WAITING, WAITING, ALL_NEW, "VIDEO1 RENDER1", paying = IMAGE to Paying.FREE),
        // 실패한 요청은 값을 치르지 않았다. 그 뒤에 한도가 모자랐다
        PICTURE_FAILED_THEN_REFUSED("FAILED/BUDGET_EXHAUSTED", WAITING, WAITING, ALL_NEW, "VIDEO1 RENDER1", paying = IMAGE to Paying.FREE),
        PICTURE_UNUSABLE("FAILED/SCENE_RESULT_UNUSABLE", WAITING, WAITING, ALL_NEW, "VIDEO1 RENDER1", paying = IMAGE to Paying.PAID),
        PICTURE_STORED("FAILED/SCENE_NOT_SAVED", WAITING, WAITING, ALL_NEW, "VIDEO1 RENDER1", paying = IMAGE to Paying.PAID),
        PICTURE_ABANDONED("CANCELLED/LEASE_EXPIRED", WAITING, WAITING, ALL_NEW, "VIDEO1 RENDER1", paying = IMAGE to Paying.PAID),
        PICTURE_BLOCKED("BLOCKED", WAITING, WAITING, ALL_NEW, "IMAGE1 VIDEO1 RENDER1"),
        // 다시 낸 뒤 막혔고 앞에 치른 값이 남았다. 사람이 취소해야 새로 만든다
        PICTURE_BLOCKED_PAID("BLOCKED/APPROVAL_STALE", WAITING, WAITING, SAME, paying = IMAGE to Paying.PAID),

        // 있는 결과는 다시 만들지 않는다
        CLIP_CANCELLED("SUCCEEDED", "CANCELLED", WAITING, "VIDEO2 RENDER2<VIDEO2", "RENDER1", made = setOf(IMAGE)),
        CLIP_REFUSED("SUCCEEDED", "FAILED/BUDGET_NO_POOL", WAITING, "VIDEO2 RENDER2<VIDEO2", "RENDER1", made = setOf(IMAGE)),

        // 합성만 멈췄다. 실행 중이거나 대조할 작업은 그대로 기다리고, 실행하지 않은 것은 새로 만든다
        RENDER_CANCELLED("RUNNING", WAITING, "CANCELLED", "VIDEO2<IMAGE1 RENDER2<VIDEO2", "VIDEO1"),
        RENDER_CANCELLED_UNKNOWN("NEEDS_RECONCILIATION", WAITING, "CANCELLED", "VIDEO2<IMAGE1 RENDER2<VIDEO2", "VIDEO1"),
        RENDER_CANCELLED_CLIP_READY("SUCCEEDED", "READY", "CANCELLED", "RENDER2<VIDEO1", made = setOf(IMAGE)),
        RENDER_CANCELLED_CLIP_RUNNING("SUCCEEDED", "RUNNING", "CANCELLED", "RENDER2<VIDEO1", made = setOf(IMAGE)),
        RENDER_CANCELLED_CLIP_RETRYING("SUCCEEDED", "RETRY_WAIT", "CANCELLED", "RENDER2<VIDEO1", made = setOf(IMAGE)),
        RENDER_CANCELLED_CLIP_UNKNOWN("SUCCEEDED", "NEEDS_RECONCILIATION", "CANCELLED", "RENDER2<VIDEO1", made = setOf(IMAGE)),
        RENDER_CANCELLED_CLIP_FAILED_OPEN(
            "SUCCEEDED", "FAILED/SCENE_UNAVAILABLE", "CANCELLED", "RENDER2<VIDEO1", paying = VIDEO to Paying.OPEN, made = setOf(IMAGE),
        ),
        RENDER_BLOCKED("SUCCEEDED", "BLOCKED", "BLOCKED", "VIDEO2 RENDER2<VIDEO2", "VIDEO1 RENDER1", made = setOf(IMAGE)),
        RENDER_BLOCKED_CLIP_PAID(
            "SUCCEEDED", "BLOCKED/APPROVAL_STALE", "BLOCKED", "RENDER2<VIDEO1", "RENDER1", paying = VIDEO to Paying.PAID, made = setOf(IMAGE),
        ),
        RENDER_FAILED("SUCCEEDED", "SUCCEEDED", "FAILED/TIMELINE_REJECTED", "RENDER2", made = setOf(IMAGE, VIDEO)),

        // 결과를 적고 작업을 끝내기 전에 멈췄다. 그 작업은 사람이 다시 내야 끝나므로 기다리지 않는다
        PICTURE_MADE_JOB_UNKNOWN("NEEDS_RECONCILIATION", WAITING, "CANCELLED", "VIDEO2 RENDER2<VIDEO2", "VIDEO1", made = setOf(IMAGE)),
        CLIP_MADE_JOB_UNKNOWN("SUCCEEDED", "NEEDS_RECONCILIATION", "CANCELLED", "RENDER2", made = setOf(IMAGE, VIDEO)),

        // 그 작업을 사람이 닫았거나 실패로 끝났다. 기다리던 작업은 열리지 않으므로 있는 결과로 이어 간다
        PICTURE_MADE_JOB_CANCELLED(
            "CANCELLED/LEASE_EXPIRED", WAITING, WAITING, "VIDEO2 RENDER2<VIDEO2", "VIDEO1 RENDER1", paying = IMAGE to Paying.PAID,
            made = setOf(IMAGE),
        ),
        CLIP_MADE_JOB_CANCELLED(
            "SUCCEEDED", "CANCELLED/LEASE_EXPIRED", WAITING, "RENDER2", "RENDER1", paying = VIDEO to Paying.PAID, made = setOf(IMAGE, VIDEO),
        ),
        CLIP_MADE_JOB_FAILED(
            "SUCCEEDED", "FAILED/SCENE_UNAVAILABLE", WAITING, "RENDER2", "RENDER1", paying = VIDEO to Paying.PAID, made = setOf(IMAGE, VIDEO),
        ),

        // 새로 만들어도 풀리지 않는다
        PICTURE_CANCELLED_OPEN("CANCELLED", WAITING, WAITING, "$REFUSED 앞 작업이 보낸 요청", paying = IMAGE to Paying.OPEN),
        PICTURE_CANCELLED_RESERVED("CANCELLED", WAITING, "CANCELLED", "$REFUSED 앞 작업이 보낸 요청", paying = IMAGE to Paying.RESERVED),
        CLIP_CANCELLED_OPEN(
            "SUCCEEDED", "CANCELLED", "FAILED", "$REFUSED 앞 작업이 보낸 요청", paying = VIDEO to Paying.OPEN, made = setOf(IMAGE),
        ),
        PICTURE_UNREADABLE(
            "FAILED/SCENE_FILE_UNREADABLE", WAITING, WAITING, "$REFUSED 앱이 만든 파일을 쓸 수 없고", paying = IMAGE to Paying.PAID,
        ),
        CLIP_UNREADABLE(
            "SUCCEEDED", "CANCELLED/SCENE_FILE_UNREADABLE", WAITING, "$REFUSED 앱이 만든 파일을 쓸 수 없고", made = setOf(IMAGE),
        ),
        PICTURE_FILE_GONE("SUCCEEDED", "FAILED/SCENE_IMAGE_MISSING", WAITING, "$REFUSED 앱이 만든 그림의 파일이 없어", made = setOf(IMAGE)),
        PICTURE_FILE_GONE_CLIP_PAID(
            "SUCCEEDED", "FAILED/SCENE_IMAGE_MISSING", WAITING, "$REFUSED 앱이 만든 그림의 파일이 없어", paying = VIDEO to Paying.PAID,
            made = setOf(IMAGE),
        ),
    }

    /** 작업이 보낸 요청의 지금 상태. FREE 는 정산했지만 쓴 것이 없는 요청이다. */
    enum class Paying { RESERVED, OPEN, FREE, PAID, RELEASED }

    @ParameterizedTest
    @EnumSource(Again::class)
    fun `a stopped production is continued without buying twice`(case: Again) {
        useScript(draft, without = setOf(0))
        val first = accept()
        val production = production(first)
        val ids = SceneStep.entries.associateWith { id(production, 0, it) }
        case.paying?.let { (step, paying) -> pay(ids.getValue(step), step, paying) }
        case.made.forEach { mine.generate(production, mine.scenes[0], step = it) }
        val (image, video) = ids.values.toList()
        listOf(image to case.image, video to case.video, RenderJob(production.id, 1).id to case.render).forEach { (id, state) -> put(id, state) }
        val before = graph(production)

        if (case.expected.startsWith(REFUSED)) {
            val response = approve(review().toFirstApproval())
            assertError(422, "UNPROCESSABLE_REQUEST", response, "/scenes/1")
            assertEquals(true, case.expected.removePrefix("$REFUSED ") in response.body(), response.body())
            assertEquals(before, graph(production))
            return
        }
        val again = accept()
        assertEquals(first["productionId"], again["productionId"])
        val after = graph(production)
        val added = after - before.keys
        assertEquals(case.expected, added.keys.joinToString(" ") { it.replace("0:", "") })
        assertEquals(case.cancelled, (before.keys).filter { before[it] != after[it] }.joinToString(" ") { it.name() })
        assertEquals(emptySet<String>(), before.keys.filter { before[it] != after[it] && after[it] != "CANCELLED" }.toSet())
        added.forEach { (job, status) -> assertEquals(if ('<' in job) WAITING else "READY", status, job) }
        val last = if (case.expected == SAME) first else accept()
        assertEquals(last["jobId"], again["jobId"], "다시 눌러도 그대로다")
        assertEquals(after, graph(production))
    }

    /** 다음 차례의 작업이 앞 차례의 파일을 찾을 수 있어야 한다. 음성을 다시 재도 같은 길이다. */
    @Test
    fun `every round asks for the same length and rounds have no gap`() {
        useScript(draft, without = setOf(0), voiceMs = 6_000)
        val production = production(accept())
        repeat(2) { round ->
            put(id(production, 0, IMAGE, round + 1), "CANCELLED")
            // 음성을 새로 만들지 않는 사전의 변경은 길이를 바꾸지 않는다
            narration.pronounce("Kafka" to "카프카 $round")
            accept()
        }
        val inputs = jdbc.sql("SELECT input ->> 'step' AS step, input ->> 'round' AS round, input ->> 'sceneMs' AS ms FROM jobs WHERE channel_id = ? AND type = 'SCENE_ASSET'")
            .param(channel).query { rs, _ -> Triple(rs.getString("step"), rs.getString("round"), rs.getString("ms")) }.set()
        assertEquals(SceneStep.entries.flatMap { step -> (1..3).map { Triple("$step", "$it", "6034") } }.toSet(), inputs)
    }

    /** 한 장면만 멈춰도 다른 장면이 만든 것과 만드는 중인 것은 그대로다. */
    @Test
    fun `only the stopped scene is made again`() {
        useScript(draft, without = setOf(0, 1, 2))
        val production = production(accept())
        SceneStep.entries.forEach { mine.generate(production, mine.scenes[0], step = it) }
        SceneStep.entries.forEach { put(id(production, 0, it), "SUCCEEDED") }
        put(id(production, 1, IMAGE), "RUNNING")
        put(id(production, 2, IMAGE), "CANCELLED")
        val before = graph(production)
        accept()
        assertEquals(
            setOf("2:IMAGE2", "2:VIDEO2<2:IMAGE2", "1:VIDEO2<1:IMAGE1", "RENDER2<1:VIDEO2,2:VIDEO2"), (graph(production) - before.keys).keys,
        )
    }

    /** 새 합성은 결과가 있는 장면을 기다리지 않는다. 그 장면의 취소된 작업을 보고 누를 때마다 새로 만들지 않는다. */
    @Test
    fun `a cancelled job with a result stops the render only once`() {
        useScript(draft, without = setOf(0, 1))
        val production = production(accept())
        SceneStep.entries.forEach { mine.generate(production, mine.scenes[0], step = it) }
        put(id(production, 0, IMAGE), "SUCCEEDED")
        put(id(production, 0, VIDEO), "CANCELLED/LEASE_EXPIRED")
        put(id(production, 1, IMAGE), "RUNNING")
        val before = graph(production)
        accept()
        val after = graph(production)
        assertEquals(setOf("1:VIDEO2<1:IMAGE1", "RENDER2<1:VIDEO2"), (after - before.keys).keys)
        accept()
        assertEquals(after, graph(production))
    }

    /** 앞의 실행은 lease 가 끝날 때까지 취소된 줄 모르고 요청을 보내거나, 산 파일을 아직 올리지 않았을 수 있다. */
    @Test
    fun `a scene cancelled while it runs is made again only after the lease ends`() {
        useScript(draft, without = setOf(0))
        val production = production(accept())
        val image = id(production, 0, IMAGE)
        start(image)
        control(image, "cancel")
        val waiting = graph(production)
        assertEquals("NEEDS_RECONCILIATION", waiting["0:IMAGE1"])
        accept()
        assertEquals(waiting, graph(production))

        control(image, "reconcile", """{"resolution":"ABANDON","status":"NEEDS_RECONCILIATION","dispatchGeneration":1}""")
        val abandoned = graph(production)
        val refused = approve(review().toFirstApproval())
        assertError(422, "UNPROCESSABLE_REQUEST", refused, "/scenes/1")
        assertEquals(true, "1분쯤 뒤에" in refused.body(), refused.body())
        assertEquals(abandoned, graph(production))

        jdbc.sql("UPDATE jobs SET next_run_at = now() - interval '1 second' WHERE id = ?").param(image).update()
        accept()
        assertEquals(ALL_NEW, (graph(production) - abandoned.keys).keys.joinToString(" ") { it.replace("0:", "") })
    }

    /** 결과를 모르는 외부 요청은 사람이 대조하도록 남긴다. 새 제작은 앞 제작의 결과를 쓰지 않는다. */
    @Test
    fun `another content of the review cancels every job of the production before it`() {
        useScript(draft, without = setOf(0, 1, 2))
        val first = accept()
        val old = production(first)
        put(id(old, 0, IMAGE), "CANCELLED")
        accept()
        put(id(old, 1, IMAGE), "RUNNING")
        put(id(old, 2, IMAGE), "NEEDS_RECONCILIATION")

        mine.link(mine.scenes[0], voiceChecked = false)
        jdbc.setContentState(mine.content, ContentState.ASSETS_PENDING)
        val second = accept()
        assertNotEquals(first["productionId"], second["productionId"])
        assertEquals(
            mapOf("1:IMAGE1" to "RUNNING", "2:IMAGE1" to "NEEDS_RECONCILIATION"), graph(old).filterValues { it != "CANCELLED" },
        )
        assertEquals(
            "1:IMAGE1 1:VIDEO1<1:IMAGE1 2:IMAGE1 2:VIDEO1<2:IMAGE1 RENDER1<1:VIDEO1,2:VIDEO1", graph(production(second)).keys.joinToString(" "),
        )
    }

    /** 모두 연결하면 만들던 장면을 취소하고 바로 합성한다. */
    @Test
    fun `linking every video renders at once`() {
        useScript(draft, without = setOf(0))
        val old = production(accept())
        mine.link(mine.scenes[0], voiceChecked = false)
        val second = accept()
        assertEquals("READY", second["jobStatus"].asString())
        assertEquals(setOf("CANCELLED"), graph(old).values.toSet())
        assertEquals(setOf("RENDER1"), graph(production(second)).keys)
    }

    /** P3-55. 연결한 장면은 없고, 차례가 여럿이면 마지막 작업이다. 조회는 아무것도 적지 않는다. */
    @Test
    fun `the review shows how each scene is going`() {
        useScript(draft, without = setOf(0, 2))
        val production = production(accept())
        assertEquals(
            listOf("1 false IMAGE1 READY null VIDEO1 $WAITING null", "3 false IMAGE1 READY null VIDEO1 $WAITING null"), progress(production),
        )

        // 첫 장면의 그림은 스스로 다시 만들기를 기다리고, 셋째 장면의 그림은 공급사 장애로 재시도를 기다린다
        val failed = id(production, 0, IMAGE)
        put(failed, "RETRY_WAIT/SCENE_GENERATION_FAILED")
        jdbc.sql("INSERT INTO scene_regenerations (production_id, scene_id, channel_id, job_id) VALUES (?, ?, ?, ?)")
            .params(production.id, mine.scenes[0], channel, failed).update()
        put(id(production, 2, IMAGE), "RETRY_WAIT/PROVIDER_UNAVAILABLE")
        assertEquals(
            listOf(
                "1 true IMAGE1 RETRY_WAIT SCENE_GENERATION_FAILED VIDEO1 $WAITING null",
                "3 false IMAGE1 RETRY_WAIT PROVIDER_UNAVAILABLE VIDEO1 $WAITING null",
            ),
            progress(production),
        )

        // 다시 만든 것도 실패했다
        put(failed, "FAILED/SCENE_GENERATION_FAILED")
        val before = everything()
        assertEquals(
            listOf(
                "1 true IMAGE1 FAILED SCENE_GENERATION_FAILED VIDEO1 $WAITING null",
                "3 false IMAGE1 RETRY_WAIT PROVIDER_UNAVAILABLE VIDEO1 $WAITING null",
            ),
            progress(production),
        )
        assertEquals(before, everything())

        accept()
        put(id(production, 2, IMAGE), "SUCCEEDED")
        assertEquals(
            listOf("1 true IMAGE2 READY null VIDEO2 $WAITING null", "3 false IMAGE1 SUCCEEDED null VIDEO2 $WAITING null"), progress(production),
        )
    }

    /** 스위치를 끄거나 제작이 낡아도 이미 접수한 것은 보인다. 새 제작은 자기 장면만 보인다. */
    @Test
    fun `the progress belongs to the current production`() {
        useScript(draft, without = setOf(0, 1))
        val old = production(accept())
        put(id(old, 0, IMAGE), "NEEDS_RECONCILIATION/OUTCOME_UNKNOWN")
        startApi("FIRST_REVIEW_ACCEPT=") { assertEquals(progress(old), progress(old, it.apiPort)) }

        mine.link(mine.scenes[0], voiceChecked = false)
        assertEquals(false, review()["currentProduction"]["valid"].asBoolean())
        assertEquals("1 false IMAGE1 NEEDS_RECONCILIATION OUTCOME_UNKNOWN VIDEO1 $WAITING null", progress(old).first())

        assertEquals(listOf("2 false IMAGE1 READY null VIDEO1 $WAITING null"), progress(production(accept())))
        mine.link(mine.scenes[1], voiceChecked = false)
        assertEquals(emptyList<String>(), progress(production(accept())))
    }

    /** 앞에서 만들지 못한 까닭이 요청이 아니라 접수를 끈 것이면, 켜기 전에는 새 작업이 생기지 않는다. */
    @Test
    fun `a stopped production is not continued while the acceptance is off`() {
        useScript(draft, without = setOf(0))
        val production = production(accept())
        startApi("FIRST_REVIEW_ACCEPT=", "FIRST_REVIEW_GENERATE=true") { api ->
            val body = review(api.apiPort).toFirstApproval()
            assertEquals(202, approve(body, api.apiPort).statusCode())
            put(id(production, 0, IMAGE), "CANCELLED")
            val before = graph(production)
            assertError(409, "JOB_STATE_CONFLICT", approve(body, api.apiPort))
            assertEquals(before, graph(production))
        }
    }

    /** 지금 제작의 장면마다 `번호 다시만들었나 단계차례 상태 오류 …` 한 줄. 차례는 [production] 의 작업 ID 로 찾는다. */
    private fun progress(production: Production, port: Int = this.port): List<String> =
        review(port)["currentProduction"].also { assertEquals("${production.id}", it["productionId"].asString()) }["scenes"].values().map { scene ->
            val sceneIndex = scene["sceneNo"].asInt() - 1
            assertEquals("${mine.scenes[sceneIndex]}", scene["sceneId"].asString())
            val steps = scene["steps"].values().map { shown ->
                val step = SceneStep.valueOf(shown["step"].asString())
                val round = (1..3).single { "${id(production, sceneIndex, step, it)}" == shown["jobId"].asString() }
                "$step$round ${shown["status"].asString()} ${shown["lastErrorCode"].stringValue(null)}"
            }
            "${scene["sceneNo"].asInt()} ${scene["regenerated"].asBoolean()} ${steps.joinToString(" ")}"
        }

    /** 이 채널의 접수가 남기는 모든 행의 수. 요청 키가 마지막이다. */
    private fun everything(): List<Int> =
        listOf("approvals", "productions", "jobs", "outbox_events", "audit_log", "narration_tracks", "idempotent_requests")
            .map { jdbc.count("$it WHERE channel_id = ?", channel) }

    private fun assertRefused(vararg paths: String, status: Int = 422) {
        val before = everything()
        assertError(status, if (status == 422) "UNPROCESSABLE_REQUEST" else "JOB_STATE_CONFLICT", approve(review().toFirstApproval()), *paths)
        assertEquals(before, everything())
    }

    private fun id(production: Production, scene: Int, step: SceneStep, round: Int = 1) =
        sceneAssetJobId(production.id, mine.scenes[scene], step, round)

    /** 제작의 작업과 상태. 이름은 `장면:단계차례<기다리는 작업` 이고 장면, 단계, 차례 순서다. */
    private fun graph(production: Production): Map<String, String> {
        val names = mine.scenes.indices.flatMap { scene ->
            SceneStep.entries.flatMap { step -> (1..3).map { id(production, scene, step, it) to "$scene:$step$it" } }
        } + (1..3).map { RenderJob(production.id, it).id to "RENDER$it" }
        val statuses = jdbc.sql("SELECT id, status FROM jobs WHERE id IN (:ids)").param("ids", names.map { it.first })
            .query { rs, _ -> rs.getObject("id", UUID::class.java) to rs.getString("status") }.list().toMap()
        val waits = jdbc.sql("SELECT job_id, depends_on_job_id FROM job_dependencies WHERE job_id IN (:ids)").param("ids", names.map { it.first })
            .query { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getObject(2, UUID::class.java) }.list().groupBy({ it.first }, { it.second })
        val byId = names.toMap()
        return names.filter { it.first in statuses }.associate { (id, name) ->
            val after = waits[id].orEmpty().map(byId::getValue).sorted()
            (if (after.isEmpty()) name else "$name<${after.joinToString(",")}") to statuses.getValue(id)
        }
    }

    private fun String.name() = replace("0:", "").substringBefore('<')

    private fun put(job: UUID, state: String) {
        val (status, error) = "$state/".split('/')
        val changed = jdbc.sql(
            """
            UPDATE jobs SET status = :status, last_error_code = NULLIF(:error, ''),
                            lease_token = CASE WHEN :status = 'RUNNING' THEN gen_random_uuid() END,
                            lease_until = CASE WHEN :status = 'RUNNING' THEN now() + interval '1 minute' END,
                            worker_id = CASE WHEN :status = 'RUNNING' THEN 'test' END
            WHERE id = :id
            """,
        ).param("status", status).param("error", error).param("id", job).update()
        assertEquals(1, changed)
    }

    /** worker 가 명령을 받아 실행을 시작한 것과 같다. */
    private fun start(job: UUID) {
        val approvals = beans.getBean(ScriptApprovals::class.java)
        val acceptance = JobAcceptance(
            beans.getBean(JobStore::class.java), beans.getBean(InboxStore::class.java), approvals,
            beans.getBean(ProductionPauseStore::class.java), "test-worker", Duration.ofMinutes(1),
        )
        val command = JobCommand(UUID.randomUUID(), "trace", channel, mine.revision.revisionNo, job, 1, JobType.SCENE_ASSET)
        assertInstanceOf(AcceptResult.Accepted::class.java, transactions.execute { acceptance.accept(command) })
    }

    private fun control(job: UUID, action: String, body: String? = null) = request(
        port, "POST", "/api/v1/jobs/$job/$action", *session.headers, "Idempotency-Key", randomKey(), body = body,
    ).json("JobAccepted", 202)

    private fun pay(job: UUID, step: SceneStep, paying: Paying) {
        val (capability, unit) = if (step == IMAGE) Capability.IMAGE to UsageUnit.IMAGES else Capability.VIDEO to UsageUnit.SECONDS
        val command = ReserveCommand(
            "$job:1", job, account.id, "FAKE", SourceMode.MOCK, "fake", capability, unit, BigDecimal.ONE, stableHash("$job"),
        )
        val now = Instant.now()
        val request = (ledger.reserve(command, now) as Reservation.Held).request
        if (paying == Paying.RESERVED) return
        assertEquals(true, ledger.markSubmitting(request.id, now))
        when (paying) {
            Paying.RELEASED -> ledger.release(request.id, now)
            Paying.FREE, Paying.PAID -> ledger.settle(
                request.id,
                UsageReceipt(
                    command.requestKey, "FAKE", capability, unit, BigDecimal.ONE, if (paying == Paying.PAID) BigDecimal.ONE else BigDecimal.ZERO,
                    UsageOutcome.SETTLED, SourceMode.MOCK, now, BigDecimal.ZERO, "USD",
                ),
                now,
            )
            else -> Unit
        }
    }

    private val path get() = "/api/v1/contents/${mine.content}"

    private fun review(port: Int = this.port): JsonNode = request(port, "GET", "$path/first-review", *session.headers).json("FirstReview")

    private fun problems(review: JsonNode = review()): List<Pair<Int?, String>> = review["problems"].values()
        .map { problem -> problem["sceneNo"].takeUnless { it.isNull }?.asInt() to problem["reason"].asString() }

    private fun approve(body: Map<String, Any>, port: Int = this.port) = request(
        port, "POST", "$path/first-approvals", *session.headers, "Idempotency-Key", randomKey(),
        body = Contracts.json.writeValueAsString(body),
    )

    /** 보고 바로 접수한다. */
    private fun accept(): JsonNode = approve(review().toFirstApproval()).json("AcceptedProduction", 202)

    private fun production(accepted: JsonNode): Production =
        checkNotNull(productions.find(channel, UUID.fromString(accepted["productionId"].asString())))

    private companion object {
        const val WAITING = "WAITING_DEPENDENCY"
        const val SAME = ""
        const val ALL_NEW = "IMAGE2 VIDEO2<IMAGE2 RENDER2<VIDEO2"
        const val REFUSED = "422"
    }
}
