package foundry.domainlayer.content.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ProductionSettingsService
import foundry.domainlayer.channel.domain.model.VoiceSource
import foundry.domainlayer.content.application.port.out.ContentStore
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.ClaimEntry
import foundry.domainlayer.content.domain.model.ClaimPlace
import foundry.domainlayer.content.domain.model.ClaimTarget
import foundry.domainlayer.content.domain.model.RevisionSummary
import foundry.support.Contracts
import foundry.support.PostgresApiTest
import foundry.support.ReviewedScript
import foundry.support.TestSession
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.insertDecision
import foundry.support.json
import foundry.support.newChannel
import foundry.support.request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import java.util.UUID

@PostgresApiTest
class SceneVideoPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val beans: BeanFactory,
    private val contents: ContentStore,
    private val approvals: ScriptApprovals,
    private val settings: ProductionSettingsService,
) {
    @Test
    fun `selection changes the plan input only and keeps the approved script`() {
        val owner = jdbc.addUser(passwords, admin = true)
        val session = owner.openSession(port)
        val channel = newChannel(port, session)
        val script = ReviewedScript(beans, Actor(owner.id, owner.loginId, admin = true), channel)
        val revision = script.edit()
        val approval = script.decide(revision)
        val scenes = checkNotNull(contents.findRevisionByMember(script.content, 1, owner.id)).scenes
        fun path(id: UUID) = "/api/v1/revisions/${revision.id}/scenes/$id"
        fun get(id: UUID, user: TestSession = session) =
            request(port, "GET", "${path(id)}/video-prompt", *user.headers)
        val first = scenes.first().id
        val other = get(scenes.last().id).body()
        val initial = get(first)
        assertEquals(200, initial.statusCode(), initial.body())
        assertEquals("MUSE", Contracts.json.readTree(initial.body()).at("/selection/tool").asString())
        val tag = initial.headers().firstValue("ETag").orElseThrow()
        fun put(user: TestSession, tool: String, version: String = tag) = request(
            port, "PUT", "${path(first)}/video-tool", *user.headers, "If-Match", version,
            body = """{"tool":"$tool"}""",
        )
        val user = jdbc.addUser(passwords)
        val viewer = user.openSession(port)
        assertEquals(404, get(first, viewer).statusCode())
        assertEquals(404, get(UUID.randomUUID()).statusCode())
        jdbc.addMember(channel, user, "VIEWER")
        assertEquals(403, put(viewer, "GOOGLE_FLOW").statusCode())
        assertEquals(400, put(session, "MUSE", "*").statusCode())
        assertEquals(422, put(session, "SELF_HOSTED").statusCode())
        val editor = jdbc.addUser(passwords)
        jdbc.addMember(channel, editor, "EDITOR")
        val saved = put(editor.openSession(port), "GOOGLE_FLOW")
        val flow = saved.json("SceneVideoPrompt")
        assertTrue(flow["text"].isNull && !flow["audio"].asBoolean() && "Muse" in flow["problem"].asString(), saved.body())
        val updated = saved.headers().firstValue("ETag").orElseThrow()
        assertNotEquals(tag, updated)
        assertEquals(409, put(session, "MUSE").statusCode())
        assertEquals(saved.body(), put(session, "GOOGLE_FLOW", updated).body())
        assertEquals(saved.body(), get(first).body())
        assertEquals(other, get(scenes.last().id).body())
        assertEquals(approval, approvals.findEffective(channel, revision.id)?.id)
        assertEquals(revision.contentHash, contents.findByMember(script.content, owner.id)?.currentRevision?.contentHash)
        val tools = request(port, "GET", "/api/v1/video-tools", *session.headers)
        assertEquals(4, Contracts.json.readTree(tools.body()).size())
    }

    /**
     * P3-38. 프롬프트와 장면 영상 화면은 승인에 고정한 방식을 따른다. 승인이 유효한지는 `ScriptApprovals` 의 판정과 같아야 한다.
     * 설정은 승인과 늘 다르게 두어 어느 쪽을 읽었는지 드러나게 한다.
     */
    @Test
    fun `the voice follows the effective approval before the current settings`() {
        val owner = jdbc.addUser(passwords, admin = true)
        val session = owner.openSession(port)
        val channel = newChannel(port, session)
        val actor = Actor(owner.id, owner.loginId, admin = true)
        val script = ReviewedScript(beans, actor, channel)
        fun choose(source: VoiceSource) {
            val saved = settings.get(actor, channel)
            val values = saved.values.copy(chosenVoiceSource = source, voiceId = "fake-ko")
            settings.save(actor, channel, saved.version, values, "voice")
        }
        fun assertVoice(expected: VoiceSource, revision: RevisionSummary, reason: String) {
            val base = "/api/v1/revisions/${revision.id}"
            val status = request(port, "GET", "$base/scene-videos", *session.headers).json("SceneVideos")
            assertEquals(expected.name, status["voiceSource"].asString(), reason)
            val path = "$base/scenes/${status.at("/scenes/0/sceneId").asString()}/video-prompt"
            val prompt = request(port, "GET", path, *session.headers).json("SceneVideoPrompt")
            val spoken = expected == VoiceSource.SCENE_VIDEO
            assertEquals(spoken, prompt["audio"].asBoolean(), reason)
            assertEquals(spoken, "우리가 쓰는 인터넷" in prompt["text"].asString(), reason)
            assertEquals(!spoken, "no audio" in prompt["text"].asString(), reason)
        }

        val revision = script.edit()
        assertVoice(VoiceSource.SCENE_VIDEO, revision, "고른 적이 없고 음색도 없다")
        choose(VoiceSource.APP_SPEECH)
        assertVoice(VoiceSource.APP_SPEECH, revision, "승인하기 전에는 지금 설정")
        choose(VoiceSource.SCENE_VIDEO)
        script.decide(revision)
        choose(VoiceSource.APP_SPEECH)
        assertVoice(VoiceSource.SCENE_VIDEO, revision, "승인한 뒤에는 고정한 방식")
        script.decide(revision, ApprovalDecision.REJECT)
        assertVoice(VoiceSource.APP_SPEECH, revision, "반려하면 앞의 승인을 쓰지 않는다")

        script.decide(revision)
        choose(VoiceSource.SCENE_VIDEO)
        assertVoice(VoiceSource.APP_SPEECH, revision, "앱 음성으로 다시 승인")
        val linked = script.link(ClaimEntry(ClaimPlace(ClaimTarget.TITLE), script.research(1).first()))
        assertVoice(VoiceSource.SCENE_VIDEO, linked, "주장 연결이 바뀌면 승인이 무효다")

        script.decideEvidence()
        script.decide(linked)
        choose(VoiceSource.APP_SPEECH)
        assertVoice(VoiceSource.SCENE_VIDEO, linked, "연결을 바꾼 뒤 다시 승인")
        script.decideEvidence(ApprovalDecision.REJECT)
        assertVoice(VoiceSource.APP_SPEECH, linked, "근거 승인이 끝나면 대본 승인도 무효다")
        val edited = script.edit()
        assertVoice(VoiceSource.APP_SPEECH, edited, "새 revision 은 아직 승인하지 않았다")

        // 제작 설정을 적지 않던 때의 승인이다. 유효하지만 고정한 방식이 없다. 연결을 이어받은 대본이라 근거 승인도 있어야 한다
        script.decideEvidence()
        val old = jdbc.insertDecision(
            channel, edited.id, edited.revisionNo, approvals.subject(channel, edited).hash, no = 1, "APPROVE", owner.id,
        )
        assertEquals(old, approvals.findEffective(channel, edited.id)?.id)
        assertVoice(VoiceSource.APP_SPEECH, edited, "스냅샷이 없는 승인")
    }
}
