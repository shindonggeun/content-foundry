package foundry.domainlayer.speech.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ProductionSettingsService
import foundry.domainlayer.channel.domain.model.VoiceSource
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.RevisionDraft
import foundry.domainlayer.content.domain.model.RevisionSummary
import foundry.domainlayer.content.domain.model.SceneDraft
import foundry.domainlayer.content.domain.model.scriptSubjectHash
import foundry.domainlayer.speech.domain.model.PronunciationDictionary
import foundry.support.PostgresApiTest
import foundry.support.ReviewedScript
import foundry.support.TestSession
import foundry.support.TestUser
import foundry.support.addMember
import foundry.support.addNarrationVoice
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.count
import foundry.support.errorWithoutTraceId
import foundry.support.insertDecision
import foundry.support.json
import foundry.support.newChannel
import foundry.support.request
import foundry.support.withScene
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import tools.jackson.databind.JsonNode
import java.util.UUID

/** P3-31. 줄 계획의 조회. 줄로 나누는 규칙은 `NarrationPlanTest`, 저장은 [NarrationPlanPostgresTest] 가 본다. */
@PostgresApiTest
class NarrationPlanReaderPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val beans: BeanFactory,
    private val settings: ProductionSettingsService,
    private val dictionaries: PronunciationDictionaryService,
    private val plans: NarrationPlanService,
) {
    private val draft = RevisionDraft(
        "제목",
        listOf(
            SceneDraft(5000, narration = "API를 부릅니다\n답이 옵니다", caption = "API 호출\n응답"),
            SceneDraft(5000, narration = "답이 옵니다", caption = "끝"),
        ),
    )
    private lateinit var owner: TestUser
    private lateinit var actor: Actor
    private lateinit var session: TestSession
    private lateinit var channel: UUID
    private lateinit var script: ReviewedScript

    @BeforeEach
    fun createScript() {
        owner = jdbc.addUser(passwords, admin = true)
        actor = Actor(owner.id, owner.loginId, admin = false)
        session = owner.openSession(port)
        channel = newChannel(port, session)
        changeVoice("fake-ko", VoiceSource.APP_SPEECH)
        script = ReviewedScript(beans, actor, channel)
    }

    @Test
    fun `a script is planned before it is approved and nothing is saved`() {
        val revision = script.edit(draft)
        val plan = view(revision)
        assertEquals("${revision.id}", plan["revisionId"].asString())
        assertEquals(listOf(false, "APP_SPEECH", "fake-ko", 0), plan.basis())
        assertTrue(plan["trackId"].isNull)
        assertEquals(emptyList<Any?>(), plan.problems())
        assertEquals(listOf(1, 2, 3), plan.lines().map { it["lineNo"].asInt() })
        assertEquals(listOf("API 호출", "응답", "끝"), plan.texts("displayText"))
        assertEquals(listOf("API를 부릅니다", "답이 옵니다", "답이 옵니다"), plan.texts("spokenText"))
        val scenes = jdbc.sql("SELECT id::text FROM scenes WHERE revision_id = ? ORDER BY seq").param(revision.id)
            .query(String::class.java).list()
        assertEquals(listOf(scenes[0], scenes[0], scenes[1]), plan.texts("sceneId"))

        dictionaries.save(actor, channel, 0, PronunciationDictionary(mapOf("API" to "에이피아이")), "trace")
        val spoken = view(revision)
        assertEquals(1, spoken["dictionaryVersion"].asInt())
        assertEquals("에이피아이를 부릅니다", spoken.texts("spokenText").first())
        assertEquals("API를 부릅니다", spoken.texts("narrationText").first())
        assertEquals(0, jdbc.count("narration_tracks WHERE channel_id = ?", channel))
    }

    @Test
    fun `every reason that the app cannot voice the script is named`() {
        val wide = "가".repeat(23)
        val broken = script.edit(draft.withScene(0) { copy(caption = "API 호출\n$wide") }.withScene(1) { copy(caption = "하나\n둘\n셋") })
        val plan = view(broken)
        assertEquals(listOf(1 to 2, 2 to null), plan.problems())
        assertTrue(plan.lines().isEmpty())
        // 음색이 문제면 대본은 보지 않는다
        changeVoice(null, VoiceSource.APP_SPEECH)
        assertEquals(listOf<Pair<Int?, Int?>>(null to null), view(broken).problems())
        changeVoice("fake-ko", VoiceSource.APP_SPEECH)

        val script = script.edit(draft)
        fun assertWhole(source: String, voice: String?, reason: String) {
            val whole = view(script)
            assertEquals(listOf(false, source, voice, 0), whole.basis())
            assertEquals(listOf<Pair<Int?, Int?>>(null to null), whole.problems())
            assertEquals(reason, whole["problems"][0]["reason"].asString())
            assertTrue(whole.lines().isEmpty())
        }
        changeVoice(null, VoiceSource.APP_SPEECH)
        assertWhole("APP_SPEECH", null, "음색을 고르지 않았습니다")
        changeVoice("fake-ko", VoiceSource.SCENE_VIDEO)
        assertWhole("SCENE_VIDEO", "fake-ko", "음성 방식이 장면 영상의 목소리입니다")
    }

    @Test
    fun `only the first hundred reasons are answered`() {
        val blank = "가" + "\n".repeat(150) + "나"
        val plan = view(script.edit(draft.withScene(0) { copy(caption = blank, narration = blank) }))
        assertEquals(List(100) { 1 to it + 2 }, plan.problems())
    }

    @Test
    fun `an effective approval keeps its voice until the script is decided again`() {
        val revision = script.edit(draft)
        script.decide(revision)
        changeVoice(null, VoiceSource.SCENE_VIDEO)
        assertEquals(listOf(true, "APP_SPEECH", "fake-ko", 0), view(revision).basis())

        // 유효한 승인이 없으면 다음 승인이 고정할 지금 설정이다
        val hash = scriptSubjectHash(revision, evidenceApprovalId = null)
        fun decide(no: Int, decision: String) =
            jdbc.insertDecision(channel, revision.id, revision.revisionNo, hash, no, decision, owner.id, emptyMap())
        decide(2, "REJECT")
        assertEquals(listOf(false, "SCENE_VIDEO", null, 0), view(revision).basis())
        // 제작 설정을 적지 않던 때의 승인
        decide(3, "APPROVE")
        assertEquals(listOf(false, "SCENE_VIDEO", null, 0), view(revision).basis())
    }

    @Test
    fun `a saved track is named while the plan stays the same`() {
        val revision = script.edit(draft)
        script.decide(revision)
        assertTrue(view(revision)["trackId"].isNull)
        val track = plans.plan(channel, revision.id)
        assertEquals("${track.id}", view(revision)["trackId"].asString())

        dictionaries.save(actor, channel, 0, PronunciationDictionary(mapOf("Kafka" to "카프카")), "trace")
        assertEquals("${track.id}", view(revision)["trackId"].asString())
        dictionaries.save(actor, channel, 1, PronunciationDictionary(mapOf("API" to "에이피아이")), "trace")
        assertTrue(view(revision)["trackId"].isNull)
        // 같은 대본을 다시 승인하면 앞 승인의 계획이 아니다
        dictionaries.save(actor, channel, 2, PronunciationDictionary(), "trace")
        assertEquals("${track.id}", view(revision)["trackId"].asString())
        script.decide(revision, ApprovalDecision.APPROVE)
        assertTrue(view(revision)["trackId"].isNull)
        assertEquals(1, jdbc.count("narration_tracks WHERE channel_id = ?", channel))
    }

    @Test
    fun `lines that already have a voice show its file`() {
        val revision = script.edit(draft)
        script.decide(revision)
        val lines = plans.plan(channel, revision.id).lines
        jdbc.addNarrationVoice(channel, lines[0], voiceId = "other")
        val asset = jdbc.addNarrationVoice(channel, lines[1], "fake-ko", durationMs = 900)
        val audio = view(revision).lines().map { it["audio"] }
        // 음색이 다른 행은 그 줄의 음성이 아니고, 같은 문구를 읽는 두 줄은 음성 하나를 함께 쓴다
        assertEquals(listOf(true, false, false), audio.map { it.isNull })
        audio.drop(1).forEach { assertEquals("$asset" to 900, it["assetId"].asString() to it["durationMs"].asInt()) }

        // 승인하기 전에도 채널에 있는 음성은 보인다
        val next = view(script.edit(draft.copy(title = "다른 제목")))
        assertEquals(listOf(true, false, false), next.lines().map { it["audio"].isNull })
    }

    @Test
    fun `only members see the current revision`() {
        val old = script.edit(draft)
        val revision = script.edit(draft.copy(title = "다른 제목"))
        listOf("VIEWER", "EDITOR", "REVIEWER").forEach { role ->
            val member = jdbc.addUser(passwords).also { jdbc.addMember(channel, it, role) }
            assertEquals(200, get(revision.id, member.openSession(port)).statusCode(), role)
        }
        val stranger = jdbc.addUser(passwords).openSession(port)
        val hidden = listOf(get(revision.id, stranger), get(old.id), get(UUID.randomUUID()))
        hidden.forEach { assertError(404, "RESOURCE_NOT_FOUND", it) }
        assertEquals(1, hidden.map(::errorWithoutTraceId).toSet().size)
        assertError(400, "VALIDATION_FAILED", get("1"), "revisionId")
        assertError(401, "AUTHENTICATION_REQUIRED", request(port, "GET", path(revision.id)))
    }

    private fun path(revision: Any) = "/api/v1/revisions/$revision/narration-plan"

    private fun get(revision: Any, by: TestSession = session) = request(port, "GET", path(revision), *by.headers)

    private fun view(revision: RevisionSummary): JsonNode = get(revision.id).json("NarrationPlan")

    private fun JsonNode.basis() = listOf(
        this["approved"].asBoolean(), this["voiceSource"].asString(), this["voiceId"].takeUnless { it.isNull }?.asString(),
        this["dictionaryVersion"].asInt(),
    )

    private fun JsonNode.problems(): List<Pair<Int?, Int?>> = this["problems"].values().map { problem ->
        fun number(name: String) = problem[name].takeUnless { it.isNull }?.asInt()
        number("sceneSeq") to number("lineNo")
    }

    private fun JsonNode.lines(): List<JsonNode> = this["lines"].values().toList()

    private fun JsonNode.texts(name: String) = lines().map { it[name].asString() }

    private fun changeVoice(voiceId: String?, source: VoiceSource) {
        val current = settings.get(actor, channel)
        settings.save(actor, channel, current.version, current.values.copy(voiceId = voiceId, chosenVoiceSource = source), "trace")
    }
}
