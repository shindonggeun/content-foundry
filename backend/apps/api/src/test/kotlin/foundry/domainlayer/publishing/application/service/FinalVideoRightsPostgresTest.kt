package foundry.domainlayer.publishing.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.content.domain.model.ContentState
import foundry.support.FinalVideoScreen
import foundry.support.PostgresApiTest
import foundry.support.ReviewedProduction
import foundry.support.addAsset
import foundry.support.addChannel
import foundry.support.addMember
import foundry.support.addRender
import foundry.support.addUser
import foundry.support.addVideoRightsUntil
import foundry.support.assertError
import foundry.support.assetRights
import foundry.support.clearedVideo
import foundry.support.confirmAssetRights
import foundry.support.getAssetRights
import foundry.support.json
import foundry.support.renderRecord
import foundry.support.rightsId
import foundry.support.setContentState
import foundry.support.whileLocked
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.util.Optional
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** P3-54, P3-56: 완성본에 든 영상을 사람이 확인한 기록으로 판정하고 승인을 그 기록에 묶는다. */
@PostgresApiTest
class FinalVideoRightsPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val videos: FinalVideos,
    private val transactions: TransactionTemplate,
    private val beans: BeanFactory,
    passwords: PasswordHasher,
) {
    /** 둘째 장면의 영상을 더 쓸 수 없게 하는 것과 화면에 보일 말. */
    enum class Ended(val word: String, val apply: FinalVideoRightsPostgresTest.() -> Unit) {
        WITHDRAWN("공개할 수 없다고 기록한 영상", { confirmAssetRights(port, session, clip).assetRights(201) }),
        EXPIRED("이용 기한이 지났습니다", { jdbc.addVideoRightsUntil(clip, evidence, owner, "now()") }),
    }

    private val owner = jdbc.addUser(passwords)
    private val actor = Actor(owner.id, owner.loginId, admin = false)
    private val session = owner.openSession(port)
    private val channel = jdbc.addChannel().also { jdbc.addMember(it, owner, "OWNER") }
    private val evidence = jdbc.addAsset(channel, kind = "IMAGE")
    private val mine = ReviewedProduction(beans, actor, channel)
    private val clip = mine.clips[1]
    private val screen = FinalVideoScreen(port, jdbc, mine, session)
    private val render = screen.finish()

    /** 기한이 있는 확인은 파일의 상태를 `REVIEW_REQUIRED` 로 둔다. 기한 안이면 기록으로 통과한다. */
    @Test
    fun `dated rights open the approval while they last`() {
        confirm(expiresAt = Instant.now().plusSeconds(3600))
        assertEquals("REVIEW_REQUIRED", fileStatus(clip))
        assertEquals(0, screen.problems().size)
        val approval = screen.decide().json("Approval", 201)["approvalId"].asString()
        assertEquals(approval, "${effective()}")
    }

    /** 파일의 상태만 `CLEARED` 이고 사람이 확인한 기록이 없으면 막는다. */
    @Test
    fun `a file status without a record is not enough`() {
        val unrecorded = mine.link(mine.scenes[1])
        jdbc.sql("UPDATE assets SET rights_status = 'CLEARED' WHERE id = ?").param(unrecorded).update()
        jdbc.addRender(mine, mine.start(), record = renderRecord(listOf(mine.clips[0], unrecorded)))
        jdbc.setContentState(mine.content, ContentState.REVIEW_REQUIRED)
        val problem = screen.problems().single()
        assertEquals(2, problem["sceneNo"].asInt())
        assertTrue("아직 확인하지 않았습니다" in problem["reason"].asString(), "$problem")
        assertError(422, "UNPROCESSABLE_REQUEST", screen.decide(), "/scenes/2")
    }

    @ParameterizedTest
    @EnumSource(Ended::class)
    fun `rights that end block the approval and a new record does not bring it back`(ended: Ended) {
        val seen = screen.see()
        ended.apply(this)
        // 확인한 뒤에 바뀐 것은 다시 보게 한다
        assertError(409, "APPROVAL_STALE", screen.decide(seen))
        val problem = screen.problems().single()
        assertTrue(problem["sceneNo"].asInt() == 2 && ended.word in problem["reason"].asString(), "$problem")
        assertError(422, "UNPROCESSABLE_REQUEST", screen.decide(), "/scenes/2")

        confirm()
        val before = screen.decide().json("Approval", 201)
        assertNotEquals(null, effective())
        ended.apply(this)
        assertNull(effective())
        // 같은 문구로 다시 확인해도 앞의 승인은 그 기록을 본 것이 아니다
        confirm()
        assertEquals(0, screen.problems().size)
        assertNull(effective())
        jdbc.setContentState(mine.content, ContentState.REVIEW_REQUIRED)
        val again = screen.decide().json("Approval", 201)
        assertNotEquals(before["subjectHash"], again["subjectHash"])
        assertEquals(again["approvalId"].asString(), "${effective()}")
    }

    /** 새 기록이 없어도 시간이 지나면 끝난다. 기록은 고칠 수 없어 이 연결에서만 트리거를 끄고 기한을 당긴다. */
    @Test
    fun `an approval ends when the record it used expires`() {
        confirm(expiresAt = Instant.now().plusSeconds(3600))
        screen.decide().json("Approval", 201)
        assertNotEquals(null, effective())
        transactions.executeWithoutResult {
            jdbc.sql("SET LOCAL session_replication_role = replica").update()
            val moved = jdbc.sql("UPDATE asset_rights SET confirmed_at = now() - interval '1 day', expires_at = now() WHERE asset_id = ? AND expires_at IS NOT NULL")
            assertEquals(1, moved.param(clip).update())
        }
        assertNull(effective())
        assertTrue("이용 기한이 지났습니다" in screen.problems().single()["reason"].asString())
    }

    /** 적힌 순서대로 하면 막히지 않는다. 승인한 뒤에 권리부터 기록하면 이유가 사라져 앞 상태로 돌아가라는 말을 볼 수 없다. */
    @Test
    fun `what to do about ended rights follows the state`() {
        Ended.EXPIRED.apply(this)
        fun reason(state: ContentState): String {
            jdbc.setContentState(mine.content, state)
            return screen.problems().single()["reason"].asString()
        }
        val waiting = reason(ContentState.REVIEW_REQUIRED)
        assertTrue("기록해야 승인할 수 있습니다" in waiting && "1차 확인" !in waiting, waiting)
        val approved = reason(ContentState.APPROVED)
        assertTrue(approved.indexOf("다시 연결하고") in 1 until approved.indexOf("기록한 뒤 1차 확인을 다시"), approved)
        val returned = reason(ContentState.ASSETS_PENDING)
        assertTrue("기록한 뒤 1차 확인을 다시" in returned && "연결" !in returned && "승인할 수" !in returned, returned)
    }

    /** 접수도 잠근 뒤의 기록으로 판정한다. */
    @Test
    fun `rights withdrawn while the decision waits are seen`() {
        val seen = screen.see()
        val response = jdbc.whileLocked(mine.content) { waiting ->
            CompletableFuture.supplyAsync { screen.decide(seen) }.also {
                waiting(1)
                Ended.WITHDRAWN.apply(this)
            }
        }.get(20, TimeUnit.SECONDS)
        assertError(409, "APPROVAL_STALE", response)
        assertNull(effective())
    }

    /** 기다리기 전에 읽은 기록으로 판정하면 끝난 승인을 유효하다고 답한다. */
    @Test
    fun `rights recorded again while waiting for the topic end the approval`() {
        screen.decide().json("Approval", 201)
        val found = jdbc.whileLocked(mine.topic, "topics") { waiting ->
            val asked = CompletableFuture.supplyAsync { Optional.ofNullable(effective()) }
            waiting(1)
            confirm()
            asked
        }.get(20, TimeUnit.SECONDS)
        assertEquals(Optional.empty<UUID>(), found)
    }

    /**
     * 승인한 완성본을 다른 콘텐츠의 장면에 다시 썼다. 완성본의 권리 상태는 합성할 때 물려받은 값이라, 그 뒤에 원본의 권리를 거둬도
     * `CLEARED` 로 남는다. 상태를 보면 거둔 영상이 다른 콘텐츠로 나간다.
     */
    @Test
    fun `a finished video reused as a scene is never cleared by its own status`() {
        screen.decide().json("Approval", 201)
        val other = ReviewedProduction(beans, actor, channel)
        jdbc.sql(
            "UPDATE scene_videos SET asset_id = :asset, audio_asset_id = :asset, voice_checked_asset_id = :asset WHERE scene_id = :scene",
        ).param("asset", render.assetId).param("scene", other.scenes[0]).update()
        val reused = FinalVideoScreen(port, jdbc, other, session).also { it.finish() }
        for (withdrawn in listOf(false, true)) {
            if (withdrawn) Ended.WITHDRAWN.apply(this)
            assertEquals("CLEARED", fileStatus(render.assetId))
            val problem = reused.problems().single()
            assertTrue(problem["sceneNo"].asInt() == 1 && "영상을 가져와 연결한 뒤" in problem["reason"].asString(), "$problem")
            assertError(422, "UNPROCESSABLE_REQUEST", reused.decide(), "/scenes/1")
        }
        assertNull(effective())
    }

    /** 확인 화면처럼 마지막 기록을 읽고 [clip] 을 다시 확인한다. */
    private fun confirm(expiresAt: Instant? = null) {
        val last = getAssetRights(port, session, clip).assetRights(200).rightsId
        val fields = clearedVideo(evidence, "lastRightsId" to "$last", "expiresAt" to expiresAt?.let { "$it" })
        confirmAssetRights(port, session, clip, fields).assetRights(201)
    }

    private fun fileStatus(asset: UUID): String =
        jdbc.sql("SELECT rights_status FROM assets WHERE id = ?").param(asset).query(String::class.java).single()

    private fun effective(): UUID? = transactions.execute { videos.findEffective(channel, mine.content) }?.id
}
