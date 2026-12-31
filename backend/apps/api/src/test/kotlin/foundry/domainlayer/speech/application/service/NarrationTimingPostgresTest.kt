package foundry.domainlayer.speech.application.service

import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ProductionSettingsService
import foundry.domainlayer.content.domain.model.RevisionDraft
import foundry.domainlayer.content.domain.model.RevisionSummary
import foundry.domainlayer.content.domain.model.SceneDraft
import foundry.domainlayer.speech.domain.model.CaptionCue
import foundry.domainlayer.speech.domain.model.CaptionProblem
import foundry.domainlayer.speech.domain.model.CommercialBlock
import foundry.domainlayer.speech.domain.model.CommercialBlockReason
import foundry.domainlayer.speech.domain.model.NarrationTimingRejectedException
import foundry.domainlayer.speech.domain.model.NarrationTrack
import foundry.global.error.ApprovalStaleException
import foundry.global.error.ResourceNotFoundException
import foundry.support.PostgresApiTest
import foundry.support.ReviewedScript
import foundry.support.TestUser
import foundry.support.addAsset
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.audioTrack
import foundry.support.count
import foundry.support.createAudioTrack
import foundry.support.errorWithoutTraceId
import foundry.support.randomSlug
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.BeanFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient

/** 저장된 트랙과 줄 음성으로 맞춘 시각과 상업 이용 판정. 계산 규칙은 `NarrationTimingTest` 가 본다. */
@PostgresApiTest
class NarrationTimingPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val beans: BeanFactory,
    private val settings: ProductionSettingsService,
    private val plans: NarrationPlanService,
    private val timings: NarrationTimingService,
    private val commercialUse: NarrationCommercialUse,
) {
    private lateinit var owner: TestUser
    private lateinit var actor: Actor
    private lateinit var channel: UUID
    private lateinit var script: ReviewedScript
    private lateinit var revision: RevisionSummary
    private lateinit var track: NarrationTrack

    @BeforeEach
    fun planTrack() {
        owner = jdbc.addUser(passwords)
        actor = Actor(owner.id, owner.loginId, admin = false)
        channel = newChannel()
        val current = settings.get(actor, channel)
        settings.save(actor, channel, current.version, current.values.copy(voiceId = "fake-ko"), "trace")
        script = ReviewedScript(beans, actor, channel)
        revision = script.edit(
            RevisionDraft(
                "제목",
                listOf(
                    SceneDraft(5000, narration = "하나를 읽습니다\n둘을 읽습니다", caption = "하나\n둘"),
                    SceneDraft(1000, narration = "셋을 읽습니다\n넷을 읽습니다", caption = "셋\n넷"),
                ),
            ),
        )
        script.decide(revision)
        track = plans.plan(channel, revision.id)
    }

    @Test
    fun `stored lines give the times of captions and scenes`() {
        listOf(700, 800, 900, 1_000).forEachIndexed { index, ms -> voice(index, ms) }
        val timing = timings.time(channel, track.id)
        assertEquals(
            listOf(CaptionCue(1, 0, 734, "하나"), CaptionCue(2, 734, 1_568, "둘"), CaptionCue(3, 1_568, 2_502, "셋"), CaptionCue(4, 2_502, 3_536, "넷")),
            timing.captions.map { it.cue },
        )
        assertEquals(listOf(0 to 1_568, 1_568 to 3_536), timing.scenes.map { it.startMs to it.endMs })
        assertEquals(track.lines.map { it.sceneId }.distinct(), timing.scenes.map { it.sceneId })
        assertEquals(listOf(5_000 to -3_432, 1_000 to 968), timing.scenes.map { it.approvedMs to it.extraMs })
        assertEquals(4, timing.voices.size)

        // 다른 채널의 트랙과 없는 트랙이 같다
        listOf(newChannel() to track.id, channel to UUID.randomUUID()).forEach { (channelId, trackId) ->
            assertThrows(ResourceNotFoundException::class.java) { timings.time(channelId, trackId) }
            assertThrows(ResourceNotFoundException::class.java) { commercialUse.findBlocks(channelId, trackId) }
        }
    }

    @Test
    fun `every line without its own voice is named`() {
        voice(0)
        voice(2, voiceId = "other-ko")
        // 같은 키라도 다른 채널의 음성은 쓰지 않는다
        voice(3, channelId = newChannel())
        val rejected = assertThrows(NarrationTimingRejectedException::class.java) { timings.time(channel, track.id) }
        val missing = "음성이 없습니다"
        assertEquals(
            listOf(CaptionProblem(2, missing), CaptionProblem(3, "저장된 음성의 음색이나 읽은 문구가 계획과 다릅니다"), CaptionProblem(4, missing)),
            rejected.problems,
        )
    }

    /** 다시 승인하면 앞 승인의 트랙은 쓰지 않고, 새 트랙이 같은 음성을 쓴다. */
    @Test
    fun `a track of an older approval is refused`() {
        track.lines.indices.forEach { voice(it) }
        val before = timings.time(channel, track.id)
        script.decide(revision)
        assertThrows(ApprovalStaleException::class.java) { timings.time(channel, track.id) }
        assertEquals(before, timings.time(channel, plans.plan(channel, revision.id).id))
        script.edit()
        assertThrows(ApprovalStaleException::class.java) { timings.time(channel, track.id) }
    }

    @Test
    fun `every line that blocks commercial use is named with its reason`() {
        voice(0)
        val unpaid = voice(1, source = "OFFICIAL_API")
        val unconfirmed = voice(2, source = "OFFICIAL_API", commercial = true, rights = "REVIEW_REQUIRED")
        val blocked = listOf(
            CommercialBlock(1, CommercialBlockReason.MOCK_VOICE), CommercialBlock(2, CommercialBlockReason.NOT_COMMERCIAL_PLAN),
            CommercialBlock(3, CommercialBlockReason.RIGHTS_NOT_CLEARED), CommercialBlock(4, CommercialBlockReason.NO_VOICE),
        )
        assertEquals(blocked, commercialUse.findBlocks(channel, track.id))

        listOf(unpaid, unconfirmed).forEach { setRights(it, "CLEARED") }
        voice(3, source = "OFFICIAL_API", commercial = true, rights = "CLEARED")
        assertEquals(blocked.take(2), commercialUse.findBlocks(channel, track.id))
    }

    @Test
    fun `cleared commercial lines pass until the rights are withdrawn`() {
        val files = track.lines.indices.map { voice(it, source = "OFFICIAL_API", commercial = true, rights = "CLEARED") }
        assertEquals(emptyList<CommercialBlock>(), commercialUse.findBlocks(channel, track.id))
        setRights(files[1], "NOT_PUBLISHABLE")
        assertEquals(listOf(CommercialBlock(2, CommercialBlockReason.RIGHTS_NOT_CLEARED)), commercialUse.findBlocks(channel, track.id))
    }

    /** 음원의 권리 확인이 줄 음성의 권리를 바꾸면 상업 이용의 판정이 음악의 증빙을 따라간다. */
    @Test
    fun `the file of a line cannot be registered as music`() {
        val session = owner.openSession(port)
        val (made, paid) = voice(0) to voice(1, source = "OFFICIAL_API", commercial = true, rights = "REVIEW_REQUIRED")
        val refused = listOf(made, paid).map { createAudioTrack(port, session, channel, it) }
        refused.forEach { assertError(422, "UNPROCESSABLE_REQUEST", it, "/assetId") }
        assertTrue(refused.all { "줄 음성" in it.body() }, refused.first().body())
        // 다른 채널의 줄 음성은 없는 파일과 같은 답이다
        val other = newChannel()
        val hidden = listOf(made, UUID.randomUUID()).map { createAudioTrack(port, session, other, it) }
        assertEquals(1, hidden.map(::errorWithoutTraceId).toSet().size)
        assertEquals(0, jdbc.count("audio_tracks WHERE asset_id IN (?, ?)", made, paid))

        val music = createAudioTrack(port, session, channel, jdbc.addAsset(channel)).audioTrack(201)
        assertEquals("REVIEW_REQUIRED", music["rightsStatus"].asString())
    }

    private fun setRights(asset: UUID, status: String) {
        jdbc.sql("UPDATE assets SET rights_status = ? WHERE id = ?").params(status, asset).update()
    }

    /** 트랙의 [index] 번째 줄을 읽은 음성과 파일을 넣고 파일 ID 를 돌려준다. */
    private fun voice(
        index: Int, durationMs: Int = 700, source: String = "MOCK", commercial: Boolean = false, rights: String = "NOT_PUBLISHABLE",
        voiceId: String = track.voiceId, channelId: UUID = channel,
    ): UUID {
        val (asset, line) = UUID.randomUUID() to track.lines[index]
        jdbc.sql(
            """
            INSERT INTO assets (id, channel_id, kind, media_type, object_key, sha256, size_bytes, duration_ms, source_mode,
                                rights_status, status, expires_at, ready_at)
            VALUES (?, ?, 'AUDIO', 'audio/wav', ?, ?, 1, ?, ?, ?, 'READY', now() + interval '1 day', now())
            """,
        ).params(asset, channelId, "channels/$channelId/assets/$asset/original.wav", "a".repeat(64), durationMs, source, rights).update()
        jdbc.sql(
            """
            INSERT INTO narration_lines (id, channel_id, line_key, voice_id, provider, model, source_mode, commercial_use,
                                         spoken_text, character_count, asset_id, duration_ms)
            VALUES (?, ?, ?, ?, 'FAKE', 'fake', ?, ?, ?, ?, ?, ?)
            """,
        ).params(
            UUID.randomUUID(), channelId, line.lineKey, voiceId, source, commercial, line.spokenText,
            line.spokenText.codePointCount(0, line.spokenText.length), asset, durationMs,
        ).update()
        return asset
    }

    private fun newChannel(): UUID = UUID.randomUUID().also {
        jdbc.sql("INSERT INTO channels (id, slug, locale, zone_id) VALUES (?, ?, 'ko-KR', 'Asia/Seoul')").params(it, randomSlug()).update()
        jdbc.addMember(it, owner, "OWNER")
    }
}
