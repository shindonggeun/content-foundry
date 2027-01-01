package foundry.domainlayer.publishing.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.content.domain.model.RevisionDraft
import foundry.domainlayer.content.domain.model.SceneDraft
import foundry.domainlayer.production.domain.model.Production
import foundry.domainlayer.provider.domain.model.Capability
import foundry.domainlayer.provider.domain.model.UsageUnit
import foundry.support.AppNarration
import foundry.support.FinalVideoScreen
import foundry.support.PostgresApiTest
import foundry.support.ReviewedProduction
import foundry.support.SceneRemakeScreen
import foundry.support.TestAccount
import foundry.support.addChannel
import foundry.support.addMember
import foundry.support.addNarrationVoice
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.count
import foundry.support.json
import foundry.support.rewriteAssets
import foundry.support.whileLocked
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture

/**
 * P3-64. 장면을 다시 만들면 앞 완성본의 최종 영상 승인은 남아 있어도 쓰지 않고 새 완성본을 따로 승인한다. 지금 만들 수 있는 장면은 시험용뿐이라
 * 승인할 수 있는 완성본은 파일을 실제 공급사가 만든 것처럼 바꿔 넣는다([publishable]).
 */
@PostgresApiTest
@TestPropertySource(properties = ["foundry.first-review.generate=true"])
class SceneRemakeApprovalPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val videos: FinalVideos,
    private val transactions: TransactionTemplate,
    beans: BeanFactory,
    passwords: PasswordHasher,
) {
    private val owner = jdbc.addUser(passwords)
    private val actor = Actor(owner.id, owner.loginId, admin = false)
    private val session = owner.openSession(port)
    private val channel = jdbc.addChannel().also { jdbc.addMember(it, owner, "OWNER") }
    private val narration = AppNarration(beans, actor, channel)
    private val mine = ReviewedProduction(
        beans, actor, channel, voiceChecked = false,
        draft = RevisionDraft(
            "제목", List(2) { SceneDraft(5000, "문장 ${it + 1}입니다", "문장 ${it + 1}", imagePrompt = "picture $it", videoPrompt = "motion $it") },
        ),
    ).also { it.scenes.forEach(it::unlink) }
    private val voices = narration.plan(mine.revision.id).lines.map {
        jdbc.addNarrationVoice(channel, it, "fake-ko", source = "OFFICIAL_API", commercial = true, rights = "CLEARED")
    }
    private val scenes = SceneRemakeScreen(beans, port, mine, session)
    private val screen = FinalVideoScreen(port, jdbc, mine, session)

    /** 두 장면을 모두 앱이 만든 완성본. */
    private lateinit var first: Production

    @BeforeEach
    fun finishFirst() {
        TestAccount(jdbc, model = "fake").apply {
            leaveAlone()
            price(UsageUnit.SECONDS, capability = Capability.VIDEO)
            listOf(UsageUnit.IMAGES, UsageUnit.SECONDS).forEach { pool("100", unit = it, at = Instant.now()) }
        }
        first = scenes.accept()
        scenes.finish(first, voices)
    }

    @Test
    fun `a video approved before the remake is not published in place of the new one`() {
        publishable()
        val approved = screen.decide().json("Approval", 201)["approvalId"].asString()
        assertEquals(approved, "${effective()}")
        val old = screen.see()

        val second = scenes.remake(0, first)
        assertEquals("RENDER_READY", state())
        assertNull(effective())
        assertTrue(screen.read()["video"].isNull)
        // 앞의 승인과 완성본은 기록으로 남는다
        assertEquals(listOf(approved), approvals())
        assertEquals(1, jdbc.count("renders WHERE production_id = ?", first.id))
        assertError(409, "CONTENT_STATE_CONFLICT", screen.decide(old))

        scenes.finish(second, voices)
        publishable()
        assertEquals("REVIEW_REQUIRED" to emptyList<String>(), state() to screen.problems().map { it["reason"].asString() })
        assertNull(effective())
        assertError(409, "APPROVAL_STALE", screen.decide(old))
        val again = screen.decide().json("Approval", 201)
        assertEquals(2, again["subjectVersion"].asInt())
        assertNotEquals(old.body["subjectHash"], again["subjectHash"].asString())
        assertEquals(again["approvalId"].asString(), "${effective()}")
        assertEquals(listOf(approved, again["approvalId"].asString()), approvals())
    }

    @Test
    fun `a rejected video is remade from the scene that was wrong`() {
        screen.decide(screen.see("REJECT")).json("Approval", 201)
        assertEquals("ASSETS_PENDING", state())
        val second = scenes.remake(1, first)
        assertEquals(2 to "RENDER_READY", second.productionNo to state())
        scenes.finish(second, voices)
        assertNull(screen.read()["lastDecision"].takeUnless { it.isNull })
        // 반려한 것은 앞 완성본이다. 새 완성본은 다시 반려하고 또 고를 수 있다
        screen.decide(screen.see("REJECT")).json("Approval", 201)
        assertEquals(3, scenes.remake(1, second).productionNo)
    }

    /** 다시 쓴 장면(2)과 새로 만든 장면(1)의 파일을 똑같이 바꾸면 같은 이유로 막힌다. */
    @ParameterizedTest
    @CsvSource(
        "MOCK, NOT_PUBLISHABLE, READY, 시험용으로 만든 장면 영상",
        "OFFICIAL_API, REVIEW_REQUIRED, READY, 이용 권리를 아직 확인하지",
        "OFFICIAL_API, NOT_PUBLISHABLE, READY, 공개할 수 없는 파일",
        "OFFICIAL_API, CLEARED, EXPIRED, 장면 영상을 찾을 수 없습니다",
    )
    fun `a file used again is judged like a file just made`(source: String, rights: String, status: String, word: String) {
        val second = scenes.remake(0, first)
        val shown = scenes.finish(second, voices)
        publishable()
        assertEquals(emptyList<String>(), screen.problems().map { it["reason"].asString() })
        val ready = if (status == "READY") "ready_at" else "NULL"
        transactions.rewriteAssets(jdbc, shown, "source_mode = '$source', rights_status = '$rights', status = '$status', ready_at = $ready")
        val found = screen.problems()
        assertEquals(listOf(1, 2), found.map { it["sceneNo"].asInt() }, "$found")
        assertEquals(1, found.map { it["reason"].asString() }.toSet().size, "$found")
        assertTrue(word in found[0]["reason"].asString(), "$found")
        assertError(422, "UNPROCESSABLE_REQUEST", screen.decide(), "/scenes/1", "/scenes/2")
    }

    /** 둘 다 콘텐츠를 잠그고 접수한다. 승인이 먼저면 그 승인을 거두고, 다시 만들기가 먼저면 결정할 완성본이 없다. */
    @ParameterizedTest
    @CsvSource("APPROVE, true, 201", "APPROVE, false, 409", "REJECT, true, 201", "REJECT, false, 409")
    fun `a decision sent together never leaves the old video approved`(decision: String, decidedFirst: Boolean, decided: Int) {
        publishable()
        val seen = screen.see(decision)
        val requests = listOf({ screen.decide(seen) }, { scenes.send(0, first) }).let { if (decidedFirst) it else it.reversed() }
        val responses = jdbc.whileLocked(mine.content) { waiting ->
            requests.mapIndexed { index, send -> CompletableFuture.supplyAsync(send).also { waiting(index + 1) } }
        }.map { it.join() }.let { if (decidedFirst) it else it.reversed() }
        assertEquals(listOf(decided, 202), responses.map { it.statusCode() }, "${responses.map { it.body() }}")
        assertEquals("RENDER_READY", state())
        assertNull(effective())
        assertEquals(if (decidedFirst) 1 else 0, approvals().size)
        assertEquals(2, jdbc.count("productions WHERE content_id = ?", mine.content))
        // 누른 사람이 못 본 승인을 거뒀는지는 감사 기록으로 안다
        val previous = if (!decidedFirst) "REVIEW_REQUIRED" else if (decision == "APPROVE") "APPROVED" else "ASSETS_PENDING"
        val audited = jdbc.sql("SELECT safe_details ->> 'previousState' FROM audit_log WHERE channel_id = ? AND action = 'SCENE_REMAKE_ACCEPTED'")
            .param(channel).query(String::class.java).single()
        assertEquals(previous, audited)
    }

    /** 채널의 영상과 완성본을 실제 공급사가 만들었고 권리를 확인한 것처럼 바꾼다. 앱은 아직 이런 장면을 만들지 못한다. */
    private fun publishable() {
        val files = jdbc.sql("SELECT id FROM assets WHERE channel_id = ? AND kind = 'VIDEO'").param(channel).query(UUID::class.java).list().filterNotNull()
        transactions.rewriteAssets(jdbc, files, "source_mode = 'OFFICIAL_API', rights_status = 'CLEARED'")
    }

    private fun effective(): UUID? = transactions.execute { videos.findEffective(channel, mine.content) }?.id

    private fun approvals(): List<String> =
        jdbc.sql("SELECT id::text FROM approvals WHERE channel_id = ? AND kind = 'FINAL_VIDEO' ORDER BY subject_version").param(channel)
            .query(String::class.java).list().filterNotNull()

    private fun state(): String = jdbc.sql("SELECT state FROM contents WHERE id = ?").param(mine.content).query(String::class.java).single()
}
