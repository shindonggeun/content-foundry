package foundry.domainlayer.production.domain.model

import foundry.domainlayer.channel.domain.model.VideoTool
import foundry.domainlayer.channel.domain.model.VoiceSource
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.FirstReviewDecision
import foundry.domainlayer.topic.domain.model.TopicStatus
import foundry.global.hash.stableHash
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/** P3-43: 1차 확인이 묶이는 해시와, 접수하지 않는 이유. */
class ProductionReviewTest {
    private val id = UUID.fromString("3f2b9c1e-8a4d-4c5f-9b7a-1d2e3f405162")
    private val clip = SceneClip(id(3), voiceChecked = true, VideoTool.MUSE, visibleWatermark = false, 720, 1280, 5500)
    private val scenes = listOf(
        ProductionScene(id(1), 1, 5000, "첫 자막", "첫 내레이션", clip, "첫 그림", "첫 영상"),
        ProductionScene(id(2), 2, 7000, "둘째 자막", "둘째 내레이션", clip = null, imagePrompt = null, videoPrompt = null),
    )

    /** 기준값은 이 코드가 아니라 규칙만 보고 따로 계산했다. 저장된 승인이 이 값으로 유효한지 정해지므로 규칙을 바꾸면 접두어를 올린다. */
    @Test
    fun `stored approvals stay valid`() {
        assertEquals("49bb992fb9297cd8457b7667de50f2c82f0d8a7a2aed40c3c032c5c60a1ffc3e", topicHash("해저 케이블", brief = null))
        assertEquals("0648f7776701b8b78cfb73b0075920b83e4c07cbe2dbd2637361704ae8909ccb", topicHash("해저 케이블", brief = "수리선이 잇는다"))
        assertEquals(
            "a579f9c53aeb166841f24097c8f2ecd8f7128524f0ef8dfb58cf5c7bc6b00a17",
            productionSubjectHash(id, VoiceSource.SCENE_VIDEO, "default", scenes, narrationTrackId = null),
        )
        val second = SceneClip(id(5), voiceChecked = false, VideoTool.GOOGLE_FLOW, visibleWatermark = true, 1080, 1920, 7200)
        val linked = listOf(scenes[0], scenes[1].copy(clip = second))
        assertEquals(
            // 줄 계획을 해시에 넣기 전의 코드도 이 값을 냈다
            "51d2a8a76d3bee37d0679a90765d9c87653904e03962709f5aa113f5ffe8dff7",
            productionSubjectHash(id, VoiceSource.SCENE_VIDEO, "test-outline", linked, narrationTrackId = null),
        )
        assertEquals(
            "c262220dd803b65c9b6262ac144791a05e09a493f6f37e39c4cb572ef49deff7",
            productionSubjectHash(id, VoiceSource.APP_SPEECH, "default", scenes, id(6)),
        )
    }

    @Test
    fun `any change to the topic changes its hash`() {
        val hashes = listOf(
            topicHash("ab", brief = null), topicHash("ab", brief = ""), topicHash("a", brief = "b"), topicHash("", brief = "ab"),
            topicHash("abc", brief = null), topicHash("ab", brief = null, id(1)),
        )
        assertEquals(hashes.size, hashes.toSet().size)
        // 상태는 해시에 넣지 않고 따로 본다
        assertEquals(topicHash("ab", brief = null), ReviewedTopic(id, "ab", null, TopicStatus.HOLD).target().hash)
    }

    @Test
    fun `any change to the linked videos or the narration changes the production hash`() {
        fun hash(
            scenes: List<ProductionScene> = this.scenes, revision: UUID = id, voiceSource: VoiceSource = VoiceSource.SCENE_VIDEO,
            captionPreset: String = "default", track: UUID? = null,
        ) = productionSubjectHash(revision, voiceSource, captionPreset, scenes, track)
        fun linked(first: SceneClip? = clip, second: SceneClip? = null) =
            hash(listOf(scenes[0].copy(clip = first), scenes[1].copy(clip = second)))
        val hashes = listOf(
            hash(), hash(revision = id(1)), hash(voiceSource = VoiceSource.APP_SPEECH), hash(captionPreset = "other"), hash(scenes.reversed()), hash(scenes.take(1)),
            hash(voiceSource = VoiceSource.APP_SPEECH, track = id(6)), hash(voiceSource = VoiceSource.APP_SPEECH, track = id(7)),
            hash(listOf(scenes[0].copy(id = id(4)), scenes[1])),
            linked(first = null), linked(second = clip), linked(first = null, second = clip),
            linked(clip.copy(assetId = id(4))), linked(clip.copy(voiceChecked = false)), linked(clip.copy(tool = VideoTool.GOOGLE_FLOW)),
            linked(clip.copy(visibleWatermark = true)), linked(clip.copy(width = 721)), linked(clip.copy(height = 1281)),
            linked(clip.copy(durationMs = 5501)),
        )
        assertEquals(hashes.size, hashes.toSet().size)
        // 장면의 글자와 길이는 revision 이 정한다
        assertEquals(hash(), hash(listOf(scenes[0].copy(approvedMs = 1, caption = "다른 자막", narration = "다른 내레이션"), scenes[1])))
    }

    @Test
    fun `each reason names its scene`() {
        fun problems(status: TopicStatus, voiceSource: VoiceSource, vararg clips: SceneClip?) = productionProblems(
            ReviewedTopic(id, "주제", null, status), voiceSource, scenes.zip(clips) { scene, clip -> scene.copy(clip = clip) },
        ).map { it.sceneNo to it.reason }
        val unheard = clip.copy(voiceChecked = false)
        assertEquals(
            setOf(TopicStatus.HOLD, TopicStatus.REJECTED),
            TopicStatus.entries.filter { problems(it, VoiceSource.SCENE_VIDEO, clip, clip).isNotEmpty() }.toSet(),
        )
        assertEquals(listOf(null to "보류하거나 반려한 주제입니다"), problems(TopicStatus.HOLD, VoiceSource.SCENE_VIDEO, clip, clip))
        assertEquals(
            listOf(1 to "연결한 영상의 목소리를 확인하지 않았습니다", 2 to "장면에 연결한 영상이 없습니다"),
            problems(TopicStatus.VERIFIED_FOR_SCRIPT, VoiceSource.SCENE_VIDEO, unheard, null),
        )
        // 앱이 음성을 만들면 영상의 목소리를 쓰지 않는다
        assertEquals(
            listOf(2 to "장면에 연결한 영상이 없습니다"),
            problems(TopicStatus.VERIFIED_FOR_SCRIPT, VoiceSource.APP_SPEECH, unheard, null),
        )
    }

    /** 만들 장면에는 두 문구가 있어야 한다. 연결한 영상이 있으면 문구를 보지 않는다. */
    @Test
    fun `a scene the app makes needs both prompts`() {
        fun problems(imagePrompt: String?, videoPrompt: String?, clip: SceneClip? = null) = productionProblems(
            ReviewedTopic(id, "주제", null, TopicStatus.VERIFIED_FOR_SCRIPT), VoiceSource.APP_SPEECH,
            listOf(scenes[0].copy(clip = clip, imagePrompt = imagePrompt, videoPrompt = videoPrompt)), generates = true,
        ).map { it.sceneNo to it.reason }
        val none = "장면에 연결한 영상이 없고, 만들 그림과 영상 문구도 없습니다"
        assertEquals(emptyList<Any>(), problems("바다", "파도"))
        assertEquals(listOf(1 to "장면에 연결한 영상이 없고, 만들 그림 문구도 없습니다"), problems(" ", "파도"))
        assertEquals(listOf(1 to "장면에 연결한 영상이 없고, 만들 영상 문구도 없습니다"), problems("바다", null))
        assertEquals(listOf(1 to none), problems(null, ""))
        assertEquals(emptyList<Any>(), problems(null, null, clip))
    }

    @Test
    fun `a decision approves only what it saw`() {
        val target = ApprovalTarget(id, 1, stableHash("a"))
        fun decision(decision: ApprovalDecision, target: ApprovalTarget) =
            FirstReviewDecision(id(9), target.id, target.version, target.hash, decision, null, id(8), Instant.EPOCH)
        val others = listOf(target.copy(id = id(1)), target.copy(version = 2), target.copy(hash = stableHash("b")))
        assertTrue(decision(ApprovalDecision.APPROVE, target).approves(target))
        others.forEach { assertFalse(decision(ApprovalDecision.APPROVE, it).approves(target), "$it") }
        assertFalse(decision(ApprovalDecision.REJECT, target).approves(target))
    }

    private fun topicHash(title: String, brief: String?, topic: UUID = id): String =
        ReviewedTopic(topic, title, brief, TopicStatus.VERIFIED_FOR_SCRIPT).target().also { assertEquals(topic to 1, it.id to it.version) }.hash

    private fun id(last: Int) = UUID.fromString("00000000-0000-4000-8000-00000000000$last")
}
