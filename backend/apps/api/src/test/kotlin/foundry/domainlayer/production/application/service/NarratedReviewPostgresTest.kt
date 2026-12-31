package foundry.domainlayer.production.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.domain.model.VoiceSource
import foundry.domainlayer.content.domain.model.ContentState
import foundry.domainlayer.content.domain.model.RevisionDraft
import foundry.domainlayer.content.domain.model.SceneDraft
import foundry.domainlayer.production.domain.model.Production
import foundry.domainlayer.production.domain.model.ProductionStop
import foundry.domainlayer.production.domain.model.productionSubjectHash
import foundry.global.error.ApprovalStaleException
import foundry.support.AppNarration
import foundry.support.Contracts
import foundry.support.PostgresApiTest
import foundry.support.ReviewedProduction
import foundry.support.addChannel
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.apiPort
import foundry.support.assertError
import foundry.support.count
import foundry.support.json
import foundry.support.randomKey
import foundry.support.request
import foundry.support.setContentState
import foundry.support.startApi
import foundry.support.toFirstApproval
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.util.UUID

/** P3-57: 앱이 만든 음성으로 하는 제작의 1차 확인. 확인한 줄 계획이 승인의 해시에 묶이고 제작은 그것만 쓴다. */
@PostgresApiTest
class NarratedReviewPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val productions: Productions,
    beans: BeanFactory,
    passwords: PasswordHasher,
) {
    private val draft = RevisionDraft(
        "제목",
        listOf(
            SceneDraft(5000, narration = "API를 부릅니다\n답이 옵니다", caption = "API 호출\n응답"),
            SceneDraft(5000, narration = "끝입니다", caption = "끝"),
        ),
    )
    private val owner = jdbc.addUser(passwords)
    private val actor = Actor(owner.id, owner.loginId, admin = false)
    private val session = owner.openSession(port)
    private val channel = jdbc.addChannel().also { jdbc.addMember(it, owner, "OWNER") }
    private val narration = AppNarration(beans, actor, channel)

    // 영상의 목소리는 듣지 않아도 된다
    private val mine = ReviewedProduction(beans, actor, channel, draft, voiceChecked = false)

    @Test
    fun `a confirmed narration is bound to the production`() {
        val track = narration.plan(mine.revision.id).also { narration.speak(it) }
        val review = review()
        assertEquals("APP_SPEECH" to 0, review["voiceSource"].asString() to review["problems"].size())
        assertEquals("${track.id}", review["narrationTrackId"].asString())
        val scenes = mine.review().scenes
        assertEquals(
            productionSubjectHash(mine.revision.id, VoiceSource.APP_SPEECH, "default", scenes, track.id),
            review["production"]["subjectHash"].asString(),
        )

        val accepted = accept()
        val production = production(accepted)
        assertNull(mine.findStop(production))
        assertEquals(track.id, productions.findNarrationTrack(production))
        assertEquals(accepted, accept())
        assertStarted(productions = 1, jobs = 1)
    }

    /** 음성은 대본 승인에 묶인다. 이 확인이 대본을 승인하면 듣지 않은 음성을 승인하게 된다. */
    @Test
    fun `the script must be approved before its voice`() {
        val revision = mine.script.edit(draft.copy(title = "다른 제목"))
        jdbc.sql("SELECT id FROM scenes WHERE revision_id = ?").param(revision.id).query(UUID::class.java).list()
            .forEach { mine.link(checkNotNull(it)) }
        jdbc.setContentState(mine.content, ContentState.AWAITING_SCRIPT_REVIEW)
        assertEquals(listOf(null to "대본을 먼저 승인하고 음성을 만들어야 합니다"), problems())
        assertRefused("contentId")
        assertEquals(0, jdbc.count("approvals WHERE kind = 'SCRIPT' AND subject_id = ?", revision.id))
    }

    @Test
    fun `missing voices are named by scene and reading saves nothing`() {
        val unplanned = listOf(null to "승인한 대본을 지금 발음 사전으로 읽은 음성이 없습니다")
        assertEquals(unplanned, problems())
        assertEquals(true, review()["narrationTrackId"].isNull)
        assertRefused("contentId")
        assertEquals(0, jdbc.count("narration_tracks WHERE channel_id = ?", channel))

        val track = narration.plan(mine.revision.id)
        narration.speak(track, listOf(1))
        assertEquals(listOf(1 to "자막 2: 음성이 없습니다", 2 to "자막 1: 음성이 없습니다"), problems())
        assertRefused("/scenes/1", "/scenes/2")
        narration.speak(track, listOf(2))
        assertEquals(listOf(2 to "자막 1: 음성이 없습니다"), problems())
        narration.speak(track, listOf(3))
        assertEquals(emptyList<Any>(), problems())
    }

    /** 장면은 승인한 길이가 아니라 음성을 따른다. */
    @Test
    fun `a video shorter than the voice of its scene is refused`() {
        narration.speak(narration.plan(mine.revision.id), durationMs = 4_000)
        jdbc.sql("UPDATE assets SET duration_ms = 5000 WHERE id IN (:clips)").param("clips", mine.clips).update()
        assertEquals(listOf(1 to "영상이 5000ms로 장면 8068ms보다 짧습니다"), problems())
        assertRefused("/scenes/1")
    }

    /** 음성이 빠져 있을 때 본 것으로는, 그 뒤에 생긴 듣지 않은 음성을 승인할 수 없다. */
    @Test
    fun `voices made after the review must be heard first`() {
        val track = narration.plan(mine.revision.id).also { narration.speak(it, listOf(1)) }
        val body = review().toFirstApproval()
        narration.speak(track)
        val approvals = approvals()
        assertError(409, "APPROVAL_STALE", approve(body))
        assertEquals(approvals, approvals())
        accept()
        assertStarted(productions = 1, jobs = 1)
    }

    @Test
    fun `voices longer than the video limit are refused as a whole`() {
        narration.speak(narration.plan(mine.revision.id), durationMs = 25_000)
        assertEquals(listOf(null, 2), problems().map { it.first }.distinct())
        assertRefused("contentId", "/scenes/2")
    }

    @Test
    fun `a dictionary changed after the review needs another voice`() {
        val track = narration.plan(mine.revision.id).also { narration.speak(it) }
        val body = review().toFirstApproval()
        narration.pronounce("API" to "에이피아이")
        val approvals = approvals()
        assertError(409, "APPROVAL_STALE", approve(body))
        assertEquals(approvals, approvals())
        assertEquals(listOf(null), problems().map { it.first })
        assertEquals(1, jdbc.count("narration_tracks WHERE channel_id = ?", channel))
        assertStarted(productions = 0, jobs = 0)

        // 이 대본의 어느 줄도 바꾸지 않는 사전이면 들은 음성 그대로다
        narration.pronounce("Kafka" to "카프카")
        approve(body).json("AcceptedProduction", 202)
        assertEquals(track.id, productions.findNarrationTrack(checkNotNull(productions.findCurrent(channel, mine.content))))
    }

    /** 새 음성을 확인하기 전까지 앞 제작은 확인한 음성으로 끝까지 간다. */
    @Test
    fun `a dictionary changed after the acceptance does not touch the production`() {
        val heard = narration.plan(mine.revision.id).also { narration.speak(it) }
        val first = accept()
        narration.pronounce("API" to "에이피아이")
        val next = narration.plan(mine.revision.id)
        assertNotEquals(heard.id, next.id)
        assertNull(mine.findStop(production(first)))
        assertEquals(heard.id, productions.findNarrationTrack(production(first)))
        assertEquals(listOf(1 to "자막 1: 음성이 없습니다"), problems())

        narration.speak(next)
        // 앞 제작은 확인한 음성으로 끝까지 가지만, 지금 확인할 음성의 제작은 아니다
        val review = review()
        assertEquals(true to true, review["currentProduction"]["valid"].asBoolean() to review["production"]["approvalId"].isNull)
        val second = accept()
        assertEquals(2, second["productionNo"].asInt())
        assertEquals(next.id, productions.findNarrationTrack(production(second)))
        assertEquals(ProductionStop.PRODUCTION_SUPERSEDED, mine.findStop(production(first)))
        assertEquals(1, jdbc.count("jobs WHERE id = ?::uuid AND status = 'CANCELLED'", first["jobId"].asString()))
        assertStarted(productions = 2, jobs = 2)
    }

    @Test
    fun `approving the script again stops the production and needs its own voice`() {
        narration.speak(narration.plan(mine.revision.id))
        val production = production(accept())
        mine.script.decide(mine.revision)
        assertEquals(ProductionStop.APPROVAL_STALE, mine.findStop(production))
        assertThrows(ApprovalStaleException::class.java) { productions.findNarrationTrack(production) }
        assertEquals(listOf(null), problems().map { it.first })
        // 문구가 같아 음성은 다시 쓴다
        narration.plan(mine.revision.id)
        assertEquals(emptyList<Any>(), problems())
    }

    /** 사전은 승인한 뒤에도 고칠 수 있어 승인한 대본도 읽을 수 없게 된다. */
    @Test
    fun `a dictionary that makes the script unreadable is explained by scene`() {
        narration.speak(narration.plan(mine.revision.id))
        narration.pronounce("답" to "가".repeat(600))
        val (scene, reason) = problems().single()
        assertEquals(1, scene)
        assertEquals("줄 2: 발음 사전을 적용한 문구가 598자를 넘어 음성이 60초를 넘습니다", reason)
        assertRefused("/scenes/1")
    }

    /** 접수는 문제가 있으면 받지 않는다. 그래도 줄 계획 없이 한 승인이 있으면 유효하지 않고 영상의 목소리로 대신하지 않는다. */
    @Test
    fun `a production without a confirmed narration is not valid`() {
        val production = mine.start()
        assertEquals(ProductionStop.PRODUCTION_SUPERSEDED, mine.findStop(production))
        assertThrows(ApprovalStaleException::class.java) { productions.findNarrationTrack(production) }
        narration.plan(mine.revision.id)
        assertEquals(ProductionStop.PRODUCTION_SUPERSEDED, mine.findStop(production))
    }

    /** P3-53. 만든 영상은 접수한 뒤에 생긴다. 확인할 것도, 접수한 제작이 유효한지도 바꾸지 않는다. */
    @Test
    fun `a video made by the app does not stand in for a linked one in the review`() {
        narration.speak(narration.plan(mine.revision.id))
        val production = production(accept())
        // 만드는 작업의 진행만 늘어난다
        fun seen() = review().also { (it["currentProduction"] as ObjectNode).remove("scenes") }
        val before = seen()
        mine.generate(production, mine.scenes[0])
        assertNull(mine.findStop(production))
        assertEquals(before, seen())
        mine.unlink(mine.scenes[0])
        assertEquals(listOf(1 to "장면에 연결한 영상이 없습니다"), problems())
        assertError(422, "UNPROCESSABLE_REQUEST", approve(review().toFirstApproval()), "/scenes/1")
    }

    @Test
    fun `nothing is accepted until the environment accepts productions`() = startApi("FIRST_REVIEW_ACCEPT=") { api ->
        narration.speak(narration.plan(mine.revision.id))
        val approvals = jdbc.count("approvals WHERE channel_id = ?", channel)
        assertError(409, "JOB_STATE_CONFLICT", approve(review().toFirstApproval(), api.apiPort))
        assertStarted(productions = 0, jobs = 0)
        assertEquals(approvals, jdbc.count("approvals WHERE channel_id = ?", channel))
    }

    private val path = "/api/v1/contents/${mine.content}"

    private fun review(): JsonNode = request(port, "GET", "$path/first-review", *session.headers).json("FirstReview")

    private fun problems(): List<Pair<Int?, String>> = review()["problems"].values()
        .map { problem -> problem["sceneNo"].takeUnless { it.isNull }?.asInt() to problem["reason"].asString() }

    private fun approve(body: Map<String, Any>, port: Int = this.port) = request(
        port, "POST", "$path/first-approvals", *session.headers, "Idempotency-Key", randomKey(),
        body = Contracts.json.writeValueAsString(body),
    )

    /** 보고 바로 접수한다. */
    private fun accept(): JsonNode = approve(review().toFirstApproval()).json("AcceptedProduction", 202)

    private fun assertRefused(vararg paths: String) {
        val approvals = approvals()
        assertError(422, "UNPROCESSABLE_REQUEST", approve(review().toFirstApproval()), *paths)
        assertEquals(approvals, approvals())
        assertStarted(productions = 0, jobs = 0)
    }

    private fun approvals() = jdbc.count("approvals WHERE channel_id = ?", channel)

    private fun production(accepted: JsonNode): Production =
        checkNotNull(productions.find(channel, UUID.fromString(accepted["productionId"].asString())))

    private fun assertStarted(productions: Int, jobs: Int) {
        assertEquals(productions, jdbc.count("productions WHERE channel_id = ?", channel))
        assertEquals(jobs, jdbc.count("jobs WHERE channel_id = ?", channel))
    }
}
