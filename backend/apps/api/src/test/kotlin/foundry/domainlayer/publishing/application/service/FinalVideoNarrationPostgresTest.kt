package foundry.domainlayer.publishing.application.service

import foundry.domainlayer.audio.application.service.SoundPlanService
import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.content.application.service.ContentService
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.ContentState
import foundry.domainlayer.content.domain.model.RevisionDraft
import foundry.domainlayer.content.domain.model.SceneDraft
import foundry.support.AppNarration
import foundry.support.Contracts
import foundry.support.FinalVideoScreen
import foundry.support.PostgresApiTest
import foundry.support.ReviewedProduction
import foundry.support.addAsset
import foundry.support.addChannel
import foundry.support.addClearedUntil
import foundry.support.addMember
import foundry.support.addNarrationVoice
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.audioTrack
import foundry.support.cleared
import foundry.support.confirmRights
import foundry.support.count
import foundry.support.createAudioTrack
import foundry.support.json
import foundry.support.music
import foundry.support.sampleSoundRequest
import foundry.support.setContentState
import foundry.support.setRights
import foundry.support.trackId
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
import java.util.UUID

/**
 * P3-56: 앱이 만든 음성을 쓴 완성본. 사람이 확인한 음성만 들었고 그 음성을 모두 공개할 수 있을 때만 승인한다. 실제 음성을 만들거나 음성의
 * 권리를 확인하는 기능이 아직 없어 그 행은 SQL 로 넣는다.
 */
@PostgresApiTest
class FinalVideoNarrationPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val videos: FinalVideos,
    private val contents: ContentService,
    private val sounds: SoundPlanService,
    private val transactions: TransactionTemplate,
    beans: BeanFactory,
    passwords: PasswordHasher,
) {
    /** 공개할 수 없는 음성과 화면에 보일 말. */
    enum class Voice(val source: String, val commercial: Boolean, val rights: String, val word: String) {
        MOCK("MOCK", false, "NOT_PUBLISHABLE", "시험용으로 만든 음성"),
        FREE_PLAN("OFFICIAL_API", false, "NOT_PUBLISHABLE", "이용이 안 되는 요금제"),
        UNCONFIRMED("OFFICIAL_API", true, "REVIEW_REQUIRED", "확인하지 않았습니다"),
        WITHDRAWN("OFFICIAL_API", true, "NOT_PUBLISHABLE", "확인하지 않았습니다"),
    }

    private val owner = jdbc.addUser(passwords)
    private val actor = Actor(owner.id, owner.loginId, admin = false)
    private val session = owner.openSession(port)
    private val channel = jdbc.addChannel().also { jdbc.addMember(it, owner, "OWNER") }
    private val narration = AppNarration(beans, actor, channel)

    /** 줄은 첫 장면에 둘, 둘째 장면에 하나다. */
    private val mine = ReviewedProduction(
        beans, actor, channel, voiceChecked = false,
        draft = RevisionDraft(
            "제목",
            listOf(
                SceneDraft(5000, narration = "API를 부릅니다\n답이 옵니다", caption = "API 호출\n응답"),
                SceneDraft(5000, narration = "끝입니다", caption = "끝"),
            ),
        ),
    )
    private val screen = FinalVideoScreen(port, jdbc, mine, session)
    private val track = narration.plan(mine.revision.id)

    @Test
    fun `a video with voices that may be published is approved and keeps the voices the person confirmed`() {
        val voices = speak()
        screen.finish(sounds = voices)
        assertEquals(emptyList<Pair<Int?, String>>(), problems())
        val approval = UUID.fromString(screen.decide().json("Approval", 201)["approvalId"].asString())
        assertEquals(approval, effective())
        // 발음 사전을 고쳐 다시 계획해도 완성본에는 확인한 음성이 들어 있다
        narration.pronounce("API" to "에이피아이")
        val next = narration.plan(mine.revision.id).also { narration.speak(it) }
        assertNotEquals(track.id, next.id)
        assertEquals(emptyList<Pair<Int?, String>>(), problems())
        assertEquals(approval, effective())

        // 음성의 권리는 해시에 없다. 거두면 끝나고 다시 확인하면 같은 승인을 쓴다
        jdbc.setRights(voices[2], "NOT_PUBLISHABLE")
        assertNull(effective())
        assertEquals(listOf<Int?>(2), problems().map { it.first })
        jdbc.setRights(voices[2], "CLEARED")
        assertEquals(approval, effective())
    }

    /** 까닭은 장면마다 한 번이고 파일의 권리 이유와 겹치지 않는다. 적힌 대로 하면 1차 확인을 다시 할 수 있다. */
    @ParameterizedTest
    @EnumSource(Voice::class)
    fun `voices that may not be published are refused by scene with what can be done`(voice: Voice) {
        screen.finish(sounds = speak(voice))
        // 요금제 때문에 막힌 음성은 파일의 권리를 확인해도 풀리지 않는다. 가짜 음성은 DB 가 확인을 받지 않는다
        for (clear in if (voice == Voice.FREE_PLAN) listOf(false, true) else listOf(false)) {
            if (clear) jdbc.sql("UPDATE assets SET rights_status = 'CLEARED' WHERE channel_id = ? AND kind = 'AUDIO'").param(channel).update()
            val found = problems()
            assertEquals(listOf<Int?>(1, 2), found.map { it.first }, "$found")
            assertTrue(found.all { (_, reason) -> voice.word in reason && "장면 영상의 목소리를 쓰도록 바꾸고" in reason }, "$found")
            val refused = screen.decide()
            assertError(422, "UNPROCESSABLE_REQUEST", refused, "/scenes/1", "/scenes/2")
            val details = Contracts.json.readTree(refused.body())["details"].values().map { it["reason"].asString() }
            assertEquals(found.map { it.second }, details)
        }
        assertEquals(0, jdbc.count("approvals WHERE channel_id = ? AND kind = 'FINAL_VIDEO'", channel))
        mine.script.reapproveWithOtherVoice(mine.revision)
        assertEquals("ASSETS_PENDING", screen.read()["state"].asString())
    }

    /** 확인한 음성이 빠졌거나 확인하지 않은 음성이 들었으면 들은 것과 다른 영상이다. 권리가 있어도 막는다. */
    @Test
    fun `a video with another voice is blocked as a whole`() {
        val voices = speak()
        val other = jdbc.addAsset(channel).also { jdbc.setRights(it, "CLEARED") }
        screen.finish(sounds = voices + other)
        assertWhole("어떤 소리를 썼는지")
        screen.finish(sounds = voices.drop(1))
        assertWhole("음성이 1차 확인에서 고른 음성과 다릅니다")
        screen.finish(sounds = voices.drop(1) + other)
        assertWhole("어떤 소리를 썼는지", "음성이 1차 확인에서 고른 음성과 다릅니다")
        assertError(422, "UNPROCESSABLE_REQUEST", screen.decide(), "renderId")
    }

    @Test
    fun `music beside the voices is judged by its own rights`() {
        val evidence = jdbc.addAsset(channel, kind = "IMAGE")
        val tune = jdbc.addAsset(channel)
        val music = createAudioTrack(port, session, channel, tune, music("title" to "배경")).audioTrack(201).trackId
        confirmRights(port, session, music, cleared(evidence)).audioTrack(201)
        val plan = transactions.execute {
            sounds.plan(channel, mine.content, mine.revision.id, sampleSoundRequest.copy(emphasisStartsMs = emptyList()), owner.id, "trace")
        }
        assertEquals(tune, plan?.music?.assetId)
        screen.finish(plan?.id, speak() + tune)
        assertEquals(emptyList<Pair<Int?, String>>(), problems())
        jdbc.addClearedUntil(music, evidence, owner, "now()")
        assertWhole("'배경'의 이용 기한이 지났습니다")
        // 계획의 음원이 아니면 같은 채널의 음악이어도 권리를 본 것이 아니다
        screen.finish(sounds = speakAgain() + tune)
        assertWhole("어떤 소리를 썼는지")
    }

    /** 연결하지 않은 장면에는 앱이 만든 영상이 든다. 완성한 뒤 바뀐 것으로 잘못 알리지 않고, 지금 만들 수 있는 것은 시험용뿐이라 그것으로 막는다. */
    @Test
    fun `a video made for a scene is judged as a file of the finished video`() {
        mine.unlink(mine.scenes[1])
        screen.finish(sounds = speak())
        val mock = "시험용 파일로 만든 완성본입니다"
        val made = "앱이 시험용으로 만든 장면 영상을 썼습니다. 이 장면에 실제 영상을 가져와 연결한 뒤"
        assertProblems(null to mock, 2 to made)
        assertError(422, "UNPROCESSABLE_REQUEST", screen.decide(), "renderId", "/scenes/2")
        // 대본 승인이 끝나 음성 방식을 몰라도 같다
        mine.script.decide(mine.revision)
        assertProblems(null to "대본 승인이 지금은 유효하지 않아", null to mock, 2 to made)
        mine.link(mine.scenes[1], voiceChecked = false)
        assertProblems(null to "대본 승인이 지금은 유효하지 않아", null to mock, null to "장면 영상이 바뀌었습니다")
    }

    /** 확인한 음성은 제작의 승인으로 찾는다. 그 승인이 끝나 찾지 못해도 조회는 실패하지 않고 이유를 한 번만 알린다. */
    @Test
    fun `a production that ended is explained once`() {
        screen.finish(sounds = speak())
        mine.decideEvidence(ApprovalDecision.REJECT)
        assertWhole("승인이 끝났습니다")
        mine.decideEvidence()
        screen.finish(sounds = speakAgain())
        assertEquals(emptyList<Pair<Int?, String>>(), problems())
        // 영상을 바꾸면 제작 승인의 해시로 확인한 음성을 찾을 수 없다
        mine.link(mine.scenes[0], voiceChecked = false)
        assertWhole("승인이 끝났습니다", "장면 영상이 바뀌었습니다")
        // 제작이 유효한지 따로 보지 않아도, 확인한 음성을 찾지 못한 것만으로 막는다
        val video = checkNotNull(videos.find(contents.get(actor, mine.content)))
        assertTrue("승인이 끝났습니다" in videos.findProblems(video, ContentState.REVIEW_REQUIRED).first().reason)
        jdbc.setContentState(mine.content, ContentState.REVIEW_REQUIRED)
        assertError(409, "APPROVAL_STALE", screen.decide())
        mine.script.decide(mine.revision)
        assertEquals("대본 승인이 지금은 유효하지 않아", problems().first().second.substringAfter("만든 ").substringBefore(" 어떤"))
        assertTrue(problems().none { "승인이 끝났습니다" in it.second })
    }

    /** 줄마다 [voice] 음성을 만든 것처럼 넣는다. 주지 않으면 공개할 수 있는 음성이다. */
    private fun speak(voice: Voice? = null): List<UUID> = track.lines.map {
        jdbc.addNarrationVoice(
            channel, it, "fake-ko", source = voice?.source ?: "OFFICIAL_API", commercial = voice?.commercial ?: true,
            rights = voice?.rights ?: "CLEARED",
        )
    }

    /** 이미 만든 음성. */
    private fun speakAgain(): List<UUID> = narration.speak(track)

    private fun problems(): List<Pair<Int?, String>> = screen.problems()
        .map { problem -> problem["sceneNo"].takeUnless { it.isNull }?.asInt() to problem["reason"].asString() }

    /** 문제가 [reasons] 뿐이고 모두 완성본 전체의 것이다. */
    private fun assertWhole(vararg reasons: String) = assertProblems(*reasons.map { null to it }.toTypedArray())

    /** 문제가 [expected] 의 장면과 말을 가진 것뿐이다. */
    private fun assertProblems(vararg expected: Pair<Int?, String>) = problems().let { found ->
        assertEquals(expected.map { it.first }, found.map { it.first }, "$found")
        found.zip(expected) { (_, reason), (_, word) -> assertTrue(word in reason, "$found") }
    }

    private fun effective(): UUID? = transactions.execute { videos.findEffective(channel, mine.content) }?.id
}
