package foundry.domainlayer.publishing.application.service

import foundry.domainlayer.audio.application.service.SoundPlanService
import foundry.domainlayer.audio.domain.model.SoundPlan
import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.content.domain.model.ContentState
import foundry.support.Contracts
import foundry.support.FinalVideoScreen
import foundry.support.PostgresApiTest
import foundry.support.ReviewedProduction
import foundry.support.addAsset
import foundry.support.addChannel
import foundry.support.addClearedUntil
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.audioTrack
import foundry.support.cleared
import foundry.support.confirmRights
import foundry.support.createAudioTrack
import foundry.support.effect
import foundry.support.json
import foundry.support.music
import foundry.support.sampleSoundRequest
import foundry.support.setContentState
import foundry.support.trackId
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
import java.util.Optional
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** P3-56: 완성본에 든 음악과 효과음. 합성할 때 쓴 계획의 음원을 지금의 권리 기록으로 판정하고, 승인을 그 기록에 묶는다. */
@PostgresApiTest
class FinalVideoSoundPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val plans: SoundPlanService,
    private val videos: FinalVideos,
    private val transactions: TransactionTemplate,
    private val beans: BeanFactory,
    passwords: PasswordHasher,
) {
    /** 음악을 더 쓸 수 없게 하는 기록과 화면에 보일 말. */
    enum class Ended(val word: String, val apply: FinalVideoSoundPostgresTest.() -> Unit) {
        WITHDRAWN("공개할 수 없다는 기록", { confirmRights(port, session, music).audioTrack(201) }),
        EXPIRED("이용 기한이 지났습니다", { jdbc.addClearedUntil(music, evidence, owner, "now()") }),
    }

    private val owner = jdbc.addUser(passwords)
    private val actor = Actor(owner.id, owner.loginId, admin = false)
    private val session = owner.openSession(port)
    private val channel = jdbc.addChannel().also { jdbc.addMember(it, owner, "OWNER") }
    private val evidence = jdbc.addAsset(channel, kind = "IMAGE")
    private val mine = ReviewedProduction(beans, actor, channel)
    private val screen = FinalVideoScreen(port, jdbc, mine, session)
    private val music = newTrack(music("title" to "잔잔한\u202E 배경"), durationMs = 60_000)
    private val effect = newTrack(effect("TRANSITION"), durationMs = 500)

    @Test
    fun `a video with cleared sound is approved with the rights it used`() {
        val plan = finish()
        assertEquals(2, plan.effects.size)
        assertEquals(0, screen.read()["problems"].size())
        val decided = screen.decide().json("Approval", 201)
        assertEquals(UUID.fromString(decided["approvalId"].asString()), effective())
    }

    /** 쓸 수 있는 소리가 없어 비워 둔 계획. 확인할 음원이 없다. */
    @Test
    fun `an empty plan passes`() {
        Ended.WITHDRAWN.apply(this)
        confirmRights(port, session, effect).audioTrack(201)
        val plan = finish()
        assertNull(plan.music)
        screen.decide().json("Approval", 201)
        assertNotEquals(null, effective())
    }

    /** 승인한 뒤에는 반려할 수 없고 권리를 다시 확인해도 승인이 살아나지 않는다. 앞 상태로 돌아왔으면 바로 다시 만든다. */
    @Test
    fun `the way out of ended sound follows the state`() {
        finish()
        Ended.EXPIRED.apply(this)
        fun reason(state: ContentState): String {
            jdbc.setContentState(mine.content, state)
            return screen.problems().single()["reason"].asString()
        }
        val waiting = reason(ContentState.REVIEW_REQUIRED)
        assertTrue("권리를 다시 확인하면" in waiting && "반려한 뒤" in waiting, waiting)
        val approved = reason(ContentState.APPROVED)
        assertTrue("장면 영상을 풀었다가 다시 연결한 뒤" in approved && "반려" !in approved && "권리를 다시" !in approved, approved)
        val returned = reason(ContentState.ASSETS_PENDING)
        assertTrue("1차 확인을 다시" in returned && "반려" !in returned && "연결" !in returned, returned)
    }

    /** 파일의 권리 상태는 만료를 모른다. 철회는 파일에도 적히지만 같은 이유를 두 번 보이지 않는다. 제목의 글 방향을 뒤집는 글자는 뺀다. */
    @ParameterizedTest
    @EnumSource(Ended::class)
    fun `sound that may no longer be used blocks the approval and says what to do`(ended: Ended) {
        finish()
        val seen = screen.see()
        ended.apply(this)
        val problem = screen.problems().single()
        val reason = problem["reason"].asString()
        assertTrue(problem["sceneNo"].isNull && "'잔잔한 배경'" in reason && ended.word in reason && "반려한 뒤" in reason, reason)
        // 확인한 뒤에 바뀐 것은 다시 보게 한다
        assertError(409, "APPROVAL_STALE", screen.decide(seen))
        val refused = screen.decide()
        assertError(422, "UNPROCESSABLE_REQUEST", refused, "renderId")
        assertEquals(reason, Contracts.json.readTree(refused.body())["details"].single()["reason"].asString())
        // 이유가 말한 대로 반려하면 다음 합성은 이 소리를 고르지 않는다
        screen.decide(screen.see("REJECT")).json("Approval", 201)
        assertNull(plan().music)
    }

    /** 같은 문구로 다시 확인해도 기록이 다르다. 앞의 승인은 그 기록을 본 것이 아니다. */
    @ParameterizedTest
    @EnumSource(Ended::class)
    fun `an approval ends with the rights it used and does not come back`(ended: Ended) {
        finish()
        val before = screen.decide().json("Approval", 201)
        ended.apply(this)
        assertNull(effective())
        confirmRights(port, session, music, cleared(evidence)).audioTrack(201)
        assertEquals(0, screen.read()["problems"].size())
        assertNull(effective())

        jdbc.setContentState(mine.content, ContentState.REVIEW_REQUIRED)
        val again = screen.decide().json("Approval", 201)
        assertNotEquals(before["subjectHash"], again["subjectHash"])
        assertEquals(UUID.fromString(again["approvalId"].asString()), effective())
    }

    /** 파일의 권리는 앞뒤로 같아 권리 기록의 ID 만 다르다. 기다리기 전에 읽은 기록으로 판정하면 끝난 승인을 유효하다고 답한다. */
    @Test
    fun `rights recorded again while waiting for the topic end the approval`() {
        finish()
        screen.decide().json("Approval", 201)
        val found = jdbc.whileLocked(mine.topic, "topics") { waiting ->
            val asked = CompletableFuture.supplyAsync { Optional.ofNullable(effective()) }
            waiting(1)
            confirmRights(port, session, music, cleared(evidence)).audioTrack(201)
            asked
        }.get(20, TimeUnit.SECONDS)
        assertEquals(Optional.empty<UUID>(), found)
    }

    /** 권리가 유효한 계획이라도 이 완성본의 것이 아니면 무엇이 들었는지 모른다. */
    @Test
    fun `a plan of another channel or script is unknown`() {
        val sibling = ReviewedProduction(beans, actor, channel)
        val foreign = ReviewedProduction(beans, actor, jdbc.addChannel().also { jdbc.addMember(it, owner, "OWNER") })
        for (other in listOf(sibling, foreign)) {
            screen.finish(plan(other).id)
            assertTrue("어떤 소리를 썼는지" in screen.problems().single()["reason"].asString())
            assertError(422, "UNPROCESSABLE_REQUEST", screen.decide(), "renderId")
            screen.decide(screen.see("REJECT")).json("Approval", 201)
        }
    }

    /** 다른 콘텐츠의 계획에 든 음악은 권리가 있어도 이 완성본의 계획으로 권리를 확인한 것이 아니다. */
    @Test
    fun `a sound outside the plan is unknown even when it is cleared`() {
        val plan = plan()
        val other = newTrack(music("title" to "다른 음악"), durationMs = 60_000)
        val elsewhere = checkNotNull(plan(ReviewedProduction(beans, actor, channel)).music)
        assertEquals(other, elsewhere.trackId)
        screen.finish(plan.id, listOf(checkNotNull(plan.music).assetId, elsewhere.assetId))
        assertTrue("어떤 소리를 썼는지" in screen.problems().single()["reason"].asString())
    }

    /** 이 제작의 대본으로 소리를 계획하고, 합성이 그 음원을 모두 넣은 완성본을 적는다. */
    private fun finish(): SoundPlan = plan().also { plan ->
        screen.finish(plan.id, (listOfNotNull(plan.music) + plan.effects).map { it.assetId }.distinct())
    }

    private fun plan(target: ReviewedProduction = mine): SoundPlan = checkNotNull(
        transactions.execute {
            plans.plan(target.channel, target.content, target.revision.id, sampleSoundRequest.copy(emphasisStartsMs = emptyList()), owner.id, "trace")
        },
    )

    private fun newTrack(fields: Map<String, Any?>, durationMs: Int): UUID {
        val asset = jdbc.addAsset(channel, durationMs = durationMs)
        val track = createAudioTrack(port, session, channel, asset, fields).audioTrack(201).trackId
        confirmRights(port, session, track, cleared(evidence)).audioTrack(201)
        return track
    }

    private fun effective(): UUID? = transactions.execute { videos.findEffective(channel, mine.content) }?.id
}
