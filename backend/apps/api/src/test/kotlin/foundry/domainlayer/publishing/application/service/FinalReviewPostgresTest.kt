package foundry.domainlayer.publishing.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.ClaimEntry
import foundry.domainlayer.content.domain.model.ClaimPlace
import foundry.domainlayer.content.domain.model.ClaimTarget
import foundry.domainlayer.content.domain.model.ContentState
import foundry.global.hash.stableHash
import foundry.support.AddedRender
import foundry.support.PostgresApiTest
import foundry.support.ReviewedProduction
import foundry.support.TestSession
import foundry.support.addAsset
import foundry.support.addChannel
import foundry.support.addMember
import foundry.support.addRender
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.channelRows
import foundry.support.errorWithoutTraceId
import foundry.support.json
import foundry.support.renderRecord
import foundry.support.request
import foundry.support.setContentState
import foundry.support.setRights
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import tools.jackson.databind.JsonNode
import java.util.UUID

/** P3-56: 2차 확인의 조회. 지금 제작의 완성본과 승인이 묶을 해시, 승인할 수 없는 이유를 보이고 아무것도 바꾸지 않는다. */
@PostgresApiTest
class FinalReviewPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    beans: BeanFactory,
) {
    private val owner = jdbc.addUser(passwords)
    private val session = owner.openSession(port)
    private val channel = jdbc.addChannel().also { jdbc.addMember(it, owner, "OWNER") }
    private val mine = ReviewedProduction(beans, Actor(owner.id, owner.loginId, admin = false), channel)

    @Test
    fun `there is nothing to review until the video is finished`() {
        assertNothing()
        val production = mine.start()
        assertNothing()
        jdbc.addRender(mine, production)
        assertEquals("${production.id}", review()["video"]["productionId"].asString())
    }

    @Test
    fun `the finished video is shown with the hash an approval binds`() {
        mine.start()
        val production = mine.start()
        val render = jdbc.addRender(mine, production)
        val rights = clearInputs()
        jdbc.setContentState(mine.content, ContentState.REVIEW_REQUIRED)
        val review = review()
        assertEquals("${mine.content}" to "REVIEW_REQUIRED", review["contentId"].asString() to review["state"].asString())
        assertEquals(true to 0, review["lastDecision"].isNull to review["problems"].size())
        val expected = mapOf(
            "renderId" to render.id, "productionId" to production.id, "productionNo" to 2, "revisionId" to mine.revision.id,
            "revisionNo" to mine.revision.revisionNo, "assetId" to render.assetId, "sha256" to render.sha256, "sizeBytes" to 12345,
            "durationMs" to 16000, "subjectHash" to hash(production.id, render, *rights),
        ).mapValues { "${it.value}" }
        assertEquals(expected, expected.mapValues { (name, _) -> review["video"][name].asString() })
    }

    /** 순서는 렌더 기록이 정한다. DB 가 준 순서로 묶으면 바뀐 것이 없어도 승인이 끝난다. */
    @Test
    fun `the rights are bound in the order of the record`() {
        val rights = clearInputs()
        val production = mine.start()
        val render = jdbc.addRender(mine, production, record = renderRecord(mine.clips.reversed()))
        val bound = rights.take(2) + rights.drop(2).reversed()
        assertEquals(hash(production.id, render, *bound.toTypedArray()), review()["video"]["subjectHash"].asString())
    }

    /** 모르는 파일이 있으면 나머지 영상의 기록도 묶지 않는다. */
    @Test
    fun `the rights are not bound while a file is unknown`() {
        clearInputs()
        for (record in listOf("{}", renderRecord(mine.clips + UUID.randomUUID()))) {
            val production = mine.start()
            val render = jdbc.addRender(mine, production, record = record)
            assertEquals(hash(production.id, render), review()["video"]["subjectHash"].asString())
        }
    }

    /** 완성본의 기록에는 합성할 때의 권리가 남지만 판정에 쓰지 않는다. 같은 파일을 다시 만들지 않아도 이유가 사라진다. */
    @Test
    fun `the rights of the inputs are judged as they are now`() {
        val production = mine.start()
        val render = jdbc.addRender(mine, production)
        assertEquals(listOf(1, 2), problems().map { it["sceneNo"].asInt() })
        val rights = clearInputs()
        assertEquals(emptyList<JsonNode>(), problems())
        assertEquals(hash(production.id, render, *rights), review()["video"]["subjectHash"].asString())
        jdbc.setRights(mine.clips[1], "NOT_PUBLISHABLE")
        assertEquals(listOf(2), problems().map { it["sceneNo"].asInt() })
        assertEquals(hash(production.id, render), review()["video"]["subjectHash"].asString())
    }

    /** 완성본에 든 영상을 빼도 완성본에는 남아 있다. 새로 연결한 영상의 권리는 이 완성본과 관계없다. */
    @Test
    fun `the files in the video are judged and not the ones linked since`() {
        jdbc.addRender(mine, mine.start())
        clearInputs()
        val used = mine.clips[1]
        val linked = mine.link(mine.scenes[1])
        assertWhole(ENDED, "장면 영상이 바뀌었습니다")

        // 뺀 영상의 권리를 확인하거나 바꿔도 이 완성본을 승인할 수 있게 되지 않는다. 바뀌었다는 이유 하나로 막는다
        jdbc.setRights(linked, "CLEARED")
        jdbc.setRights(used, "NOT_PUBLISHABLE")
        assertWhole(ENDED, "장면 영상이 바뀌었습니다")
    }

    /** 권리를 기록하지 않은 영상은 장면에서 빼면 지울 수 있다. */
    @Test
    fun `a clip deleted after it was taken out is told once as a change`() {
        jdbc.addRender(mine, mine.start())
        jdbc.setRights(mine.clips[0], "CLEARED")
        val used = mine.clips[1]
        mine.link(mine.scenes[1])
        jdbc.sql("DELETE FROM assets WHERE id = ?").param(used).update()
        assertWhole(ENDED, "장면 영상이 바뀌었습니다")
    }

    /** 기록에 적힌 ID 를 그대로 믿으면 다른 채널의 파일이나 아직 확정하지 않은 파일의 권리로 통과한다. */
    @Test
    fun `a file of another channel or one that is not ready blocks`() {
        clearInputs()
        val foreign = jdbc.addAsset(jdbc.addChannel())
        val pending = jdbc.addAsset(channel, status = "PENDING")
        for (file in listOf(foreign, pending)) {
            jdbc.setRights(file, "CLEARED")
            val reason = reasons(renderRecord(mine.clips + file)).single()
            assertTrue("찾을 수 없습니다" in reason, reason)
        }
    }

    /** 기록은 실행기가 적은 것이라 모양을 믿지 않는다. */
    @Test
    fun `a video whose record does not say what is in it is blocked`() {
        clearInputs()
        val known = """{"id":"${mine.clips[0]}"},{"id":"${mine.clips[1]}"}"""
        assertEquals(emptyList<String>(), reasons(record = """{"inputs":[$known]}"""))
        val unknown = listOf(
            "{}", """{"inputs":null}""", """{"inputs":[]}""", """{"inputs":{"0":{"id":"${mine.clips[0]}"},"1":{"id":"${mine.clips[1]}"}}}""",
            """{"inputs":[$known,{}]}""", """{"inputs":[$known,"${mine.clips[0]}"]}""", """{"inputs":[$known,{"id":null}]}""",
            """{"inputs":[$known,{"id":"other"}]}""", """{"inputs":[$known,{"id":"1-1-1-1-1"}]}""",
        )
        for (record in unknown) {
            val reason = reasons(record).single()
            assertTrue("어떤 파일을 썼는지" in reason, "$record $reason")
        }
    }

    @Test
    fun `a video made from mock files is blocked as a whole`() {
        jdbc.addRender(mine, mine.start(), mock = true)
        clearInputs()
        assertWhole("시험용 파일로 만든 완성본")
    }

    /** 이름만 있어도 소리가 들었을 수 있다. 계획을 찾지 못하면 무엇이 들었는지 모른다. */
    @ParameterizedTest
    @ValueSource(strings = [""""0e9c8b7a-6f5d-4c3b-a291-8071605f4e3d"""", "null", "{}", """"""""])
    fun `a video whose sound plan is unknown is blocked as a whole`(plan: String) {
        val production = mine.start()
        val record = renderRecord(mine.clips, soundPlanId = "plan").replace(""""plan"""", plan)
        val render = jdbc.addRender(mine, production, record = record)
        val rights = clearInputs()
        assertWhole("어떤 소리를 썼는지")
        val bound = arrayOf("soundPlanId", plan.removeSurrounding("\""), *rights)
        assertEquals(hash(production.id, render, *bound), review()["video"]["subjectHash"].asString())
    }

    /** 제작이 묶은 대본 승인이 아니면 그 승인이 장면 영상의 목소리를 쓰더라도 이 완성본의 음성은 알 수 없다. */
    @Test
    fun `a video whose script approval was replaced or withdrawn is blocked as a whole`() {
        jdbc.addRender(mine, mine.start())
        clearInputs()
        repeat(2) {
            mine.script.reapproveWithOtherVoice(mine.revision)
            assertWhole("대본 승인이 지금은 유효하지 않아")
        }
        mine.script.decide(mine.revision, ApprovalDecision.REJECT)
        assertWhole("대본 승인이 지금은 유효하지 않아")
    }

    /** 대본 승인의 결정은 그대로여도 연결한 근거의 승인이 끝나면 함께 끝난다. */
    @Test
    fun `a video whose linked evidence lost its approval is blocked as a whole`() {
        val claim = mine.script.research(2).first()
        mine.script.decideEvidence(researchRevision = 2)
        val linked = mine.script.link(ClaimEntry(ClaimPlace(ClaimTarget.TITLE), claim), researchRevision = 2)
        mine.script.decide(linked)
        jdbc.addRender(mine, mine.start())
        clearInputs()
        assertEquals(emptyList<JsonNode>(), problems())
        mine.script.decideEvidence(ApprovalDecision.REJECT, researchRevision = 2)
        assertWhole("대본 승인이 지금은 유효하지 않아")
    }

    /** 대본 승인은 그대로인데 제작이 묶은 다른 승인이 끝났다. 접수가 이유 없이 거절하기 전에 여기서 알린다. */
    @Test
    fun `a video whose production is no longer valid says what to approve again`() {
        jdbc.addRender(mine, mine.start())
        clearInputs()
        mine.decideEvidence(ApprovalDecision.REJECT)
        assertWhole(ENDED)
        jdbc.setContentState(mine.content, ContentState.APPROVED)
        assertTrue("장면 영상을 풀었다가 다시 연결한 뒤" in problems().single()["reason"].asString())
        // 다시 승인해도 제작이 묶은 승인은 아니다
        mine.decideEvidence()
        assertWhole(ENDED)

        jdbc.addRender(mine, mine.start())
        assertEquals(emptyList<JsonNode>(), problems())
        jdbc.sql("UPDATE topics SET status = 'HOLD' WHERE id = ?").param(mine.topic).update()
        assertWhole(ENDED)
        // 대본 승인까지 끝나면 어떤 음성인지 모른다는 이유 하나로 알린다
        mine.script.decide(mine.revision, ApprovalDecision.REJECT)
        assertWhole("대본 승인이 지금은 유효하지 않아")
    }

    @Test
    fun `a video of an earlier production or script is not shown`() {
        jdbc.addRender(mine, mine.start())
        val next = mine.start()
        assertNothing()
        jdbc.addRender(mine, next)
        assertEquals("${next.id}", review()["video"]["productionId"].asString())
        mine.script.edit()
        assertNothing()
    }

    @Test
    fun `only members see it, even after archiving`() {
        jdbc.addRender(mine, mine.start())
        val viewer = jdbc.addUser(passwords).also { jdbc.addMember(channel, it, "VIEWER") }.openSession(port)
        val other = jdbc.addUser(passwords).also { jdbc.addMember(jdbc.addChannel(), it, "OWNER") }.openSession(port)
        for (archived in listOf(null, "contents" to mine.content, "channels" to channel)) {
            archived?.let { (table, id) -> jdbc.sql("UPDATE $table SET archived_at = now() WHERE id = ?").param(id).update() }
            assertEquals(review(), review(viewer))
            // 다른 채널의 주인도 없는 콘텐츠와 같은 답을 받는다
            val refused = get("${mine.content}", other)
            assertError(404, "RESOURCE_NOT_FOUND", refused)
            assertEquals(errorWithoutTraceId(get("${UUID.randomUUID()}", other)), errorWithoutTraceId(refused))
        }
        assertError(400, "VALIDATION_FAILED", get("1", session), "contentId")
    }

    @Test
    fun `reading changes no row of the channel`() {
        jdbc.addRender(mine, mine.start())
        val before = jdbc.channelRows(channel)
        assertTrue(before.getValue("renders").isNotEmpty() && before.getValue("contents").isNotEmpty())
        review()
        assertEquals(before, jdbc.channelRows(channel))
    }

    private fun get(content: String, session: TestSession) =
        request(port, "GET", "/api/v1/contents/$content/final-review", *session.headers)

    private fun review(session: TestSession = this.session): JsonNode = get("${mine.content}", session).json("FinalReview")

    /** 이유는 화면에 그대로 나오므로 코드의 이름이 섞이지 않았는지 언제나 본다. */
    private fun problems(): List<JsonNode> = review()["problems"].values().toList().onEach {
        assertFalse(Regex("[A-Za-z_#]").containsMatchIn(it["reason"].asString()), "$it")
    }

    /** 새 제작을 [record] 로 완성했을 때의 이유. */
    private fun reasons(record: String): List<String> {
        jdbc.addRender(mine, mine.start(), record = record)
        return problems().map { it["reason"].asString() }
    }

    private fun assertNothing() = review().let { assertEquals(true to 0, it["video"].isNull to it["problems"].size()) }

    /** 문제가 [reasons] 뿐이고 모두 장면이 아니라 완성본 전체의 것이다. */
    private fun assertWhole(vararg reasons: String) = problems().let { found ->
        assertEquals(reasons.size, found.size, "$found")
        found.zip(reasons) { problem, reason ->
            assertTrue(problem["sceneNo"].isNull && reason in problem["reason"].asString(), "$problem")
        }
    }

    private fun hash(production: UUID, render: AddedRender, vararg bound: String): String = stableHash(
        "approval-final-video-v1", "renderId", "${render.id}", "productionId", "$production", "revisionId", "${mine.revision.id}",
        "contentHash", mine.revision.contentHash, "outputSha256", render.sha256, "timelineSha256", render.timelineSha256, *bound,
    )

    /** 든 영상의 권리를 모두 확인하고, 그때 해시 뒤에 붙는 값을 돌려준다. */
    private fun clearInputs(): Array<String> {
        val rights = mine.clips.map { jdbc.setRights(it, "CLEARED") }
        return arrayOf("videoRightsRecordIds", "${rights.size}", *rights.map { "$it" }.toTypedArray())
    }

    private companion object {
        /** 제작이 더 유효하지 않을 때의 이유. */
        const val ENDED = "승인이 끝났습니다"
    }
}
