package foundry.domainlayer.render.domain.model

import foundry.domainlayer.asset.domain.model.AssetKind
import foundry.domainlayer.asset.domain.model.AssetRightsBlockReason
import foundry.domainlayer.asset.domain.model.AssetRightsBlocker
import foundry.domainlayer.asset.domain.model.AssetRightsReport
import foundry.domainlayer.asset.domain.model.RightsStatus
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.storage.domain.model.FinalKey
import foundry.support.TimelineSamples.id
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.time.Instant
import java.util.UUID

/** P3-56: 완성본에 든 파일 때문에 승인할 수 없는 이유. 완성본에는 11번과 12번 영상이 들었다. */
class RenderBlocksTest {
    private val render = render()
    private val scenes = scenes(11, 12)
    private val cleared = listOf(file(11), file(12))

    /** 소리 계획의 음원 21번도 든 완성본. 계획에는 22번도 있다. */
    private val withSound = render(inputs = setOf(11, 12, 21), sound = true)

    @Test
    fun `a video whose every file is cleared passes`() = assertEquals(emptyList<RenderBlock>(), renderBlocks(render, scenes, cleared))

    @ParameterizedTest
    @CsvSource("MANUAL_IMPORT, REVIEW_REQUIRED", "MANUAL_IMPORT, NOT_PUBLISHABLE", "MOCK, NOT_PUBLISHABLE", "MOCK, CLEARED")
    fun `a file that may not be published blocks every scene that shows it`(mode: SourceMode, rights: RightsStatus) =
        assertEquals(listOf(1, 3), numbers(render, scenes(12, 11, 12), listOf(file(11), file(12, mode, rights))))

    @Test
    fun `a file that is gone blocks its scene`() {
        assertEquals(listOf(1), numbers(render, scenes, cleared.drop(1)))
        assertEquals(listOf(1, 2, 3), numbers(render, scenes(12, 11, 12), emptyList()))
    }

    /** 장면에 새로 연결한 12번 대신의 13번은 완성본에 없으므로 그 권리는 보지 않는다. */
    @Test
    fun `the files in the video are judged even after a scene shows another one`() {
        val relinked = scenes(11, 13)
        assertEquals(listOf(null), numbers(render, relinked, cleared))
        // 남아 있는 11번의 문제는 그대로 알린다
        assertEquals(listOf(null, 1), numbers(render, relinked, listOf(file(11, rights = RightsStatus.REVIEW_REQUIRED), file(12))))
    }

    /** 다시 만들면 들지 않을 영상의 권리를 확인하거나 바꾸라고 하지 않는다. 바뀌었다는 이유가 남아 승인은 여전히 막힌다. */
    @Test
    fun `a clip taken out of the scenes is told once as a change`() {
        val relinked = scenes(11, 13)
        for (used in listOf(null, file(12, rights = RightsStatus.NOT_PUBLISHABLE), file(12, SourceMode.MOCK))) {
            val found = renderBlocks(render, relinked, listOfNotNull(file(11), used))
            assertTrue("장면 영상이 바뀌었습니다" in found.single().reason, "$found")
        }
        // 모든 장면이 완성본에 든 영상을 가리키면 바뀐 것을 알 수 없다. 찾지 못한 파일은 그대로 알린다
        assertEquals(listOf(null), numbers(render, scenes(11, 11), listOf(file(11))))
        // 음원은 장면에 연결하지 않으므로 영상이 바뀌어도 알린다
        val unchecked = file(21, rights = RightsStatus.REVIEW_REQUIRED, kind = AssetKind.AUDIO)
        assertEquals(listOf(null, null), numbers(withSound, relinked, cleared + unchecked))
    }

    @Test
    fun `a video whose scenes changed is blocked as a whole`() {
        for (changed in listOf(scenes(11, null), scenes(11, 11), scenes(11, 12, 13))) {
            assertEquals(listOf(null), numbers(render, changed, cleared))
        }
    }

    /** 둘째 장면의 12번은 앱이 만들었다. 든 파일이므로 연결한 영상과 똑같이 판정하고 할 일만 다르다. */
    @Test
    fun `a video made by the app is judged like a linked one`() {
        val made = listOf(SceneVideo(1, id(11)), SceneVideo(2, id(12), made = true))
        assertEquals(emptyList<RenderBlock>(), renderBlocks(render, made, cleared))
        val problems = mapOf(
            null to "앱이 만든 장면 영상을 찾을 수 없습니다. 이 장면에 영상을 가져와 연결한 뒤",
            file(12, SourceMode.MOCK, RightsStatus.NOT_PUBLISHABLE) to "시험용으로 만든 장면 영상을 썼습니다. 이 장면에 실제 영상을 가져와 연결한 뒤",
            file(12, rights = RightsStatus.REVIEW_REQUIRED) to "권리를 아직 확인하지 않았습니다",
            file(12, rights = RightsStatus.NOT_PUBLISHABLE) to "공개할 수 없다고 기록한 영상을 썼습니다",
        )
        for ((used, word) in problems) {
            val found = renderBlocks(render, made, listOfNotNull(file(11), used)).single()
            assertTrue(found.sceneNo == 2 && word in found.reason, "$found")
            // 연결한 영상이면 앱이 만들었다고 하지 않는다
            assertTrue("앱이" !in renderBlocks(render, scenes, listOfNotNull(file(11), used)).single().reason)
        }
        // 다시 만들었거나, 그 장면에 영상을 연결했거나, 만든 것이 없어졌다
        for (now in listOf(SceneVideo(2, id(13), made = true), SceneVideo(2, id(13)), SceneVideo(2, null))) {
            assertTrue("장면 영상이 바뀌었습니다" in renderBlocks(render, listOf(made[0], now), cleared).single().reason)
        }
    }

    /** 기한이 지난 것은 다시 확인하면 된다. 승인한 뒤에는 다시 확인해도 앞의 승인이 살아나지 않아 1차 확인으로 돌아가야 한다. */
    @Test
    fun `what to do about unconfirmed rights follows the approval`() {
        fun reason(rights: RightsStatus, approved: Boolean, vararg expired: Int) =
            renderBlocks(render, scenes, listOf(file(11), file(12, rights = rights)), expired = expired.toSet(), approved = approved).single().reason
        for (approved in listOf(false, true)) {
            val unconfirmed = reason(RightsStatus.REVIEW_REQUIRED, approved)
            val expired = reason(RightsStatus.CLEARED, approved, 12)
            assertTrue("아직 확인하지 않았습니다" in unconfirmed && "기한이 지났습니다" in expired, "$unconfirmed $expired")
            assertEquals(listOf(approved, approved), listOf(unconfirmed, expired).map { RELINK_VIDEOS in it })
        }
    }

    /** 다른 콘텐츠의 완성본을 장면에 쓴 것도 같다. 확인한 기록을 남길 수 없으므로 확인하라고 하지 않는다. */
    @Test
    fun `a video that takes no rights record must be replaced`() {
        for (mode in SourceMode.entries - SourceMode.MANUAL_IMPORT - SourceMode.MOCK) {
            val reason = renderBlocks(render, scenes, listOf(file(11), file(12, mode, RightsStatus.REVIEW_REQUIRED))).single().reason
            assertTrue("영상을 가져와 연결한 뒤" in reason, reason)
        }
    }

    /** 줄 음성과 음원은 장면에 연결하지 않는다. 그래도 권리는 본다. */
    @Test
    fun `a sound in the video is not a changed scene`() {
        assertEquals(emptyList<Int?>(), numbers(withSound, scenes, cleared + file(21, kind = AssetKind.AUDIO)))
        val unchecked = file(21, rights = RightsStatus.REVIEW_REQUIRED, kind = AssetKind.AUDIO)
        assertEquals(listOf(null), numbers(withSound, scenes, cleared + unchecked))
    }

    /** 부르는 쪽이 권리 기록에서 이유를 찾은 음원만 뺀다. */
    @Test
    fun `a sound that was already reported is not repeated`() {
        val withdrawn = cleared + listOf(21, 22).map { file(it, rights = RightsStatus.NOT_PUBLISHABLE, kind = AssetKind.AUDIO) }
        val both = render(inputs = setOf(11, 12, 21, 22), sound = true)
        assertEquals(listOf(null), renderBlocks(both, scenes, withdrawn, reported = setOf(id(21))).map { it.sceneNo })
        assertEquals(emptyList<RenderBlock>(), renderBlocks(both, scenes, withdrawn, reported = setOf(id(21), id(22))))
    }

    @Test
    fun `a mock video, unplanned sound and unknown files are blocked as a whole`() {
        assertEquals(listOf(null), numbers(render(mock = true), scenes, cleared))
        // 계획이 없으면 음원의 만료를 볼 곳이 없다
        assertEquals(listOf(null), numbers(render(inputs = setOf(11, 12, 21)), scenes, cleared + file(21, kind = AssetKind.AUDIO)))
        assertEquals(listOf(null), numbers(render(inputs = null), scenes, emptyList()))
        // 적힌 계획이 이 제작의 것이 아니면 권리를 볼 음원을 모른다. 든 파일을 읽지 못해도 함께 알린다
        val unknown = withSound.with(soundPlan = RecordedSoundPlan("other", id = null, assetIds = emptySet()))
        assertEquals(listOf(null), numbers(unknown, scenes, cleared + file(21, kind = AssetKind.AUDIO)))
        assertEquals(listOf(null, null), numbers(render(inputs = null).with(unknown.soundPlan), scenes, emptyList()))
    }

    /** 사람이 확인한 앱 음성은 31번과 32번이다. */
    @Test
    fun `only the confirmed voices and the planned sounds may be heard`() {
        val confirmed = setOf(id(31), id(32))
        fun reasons(voices: Set<UUID>?, vararg sounds: Int, plan: Boolean = false): List<String> {
            val files = cleared + sounds.map { file(it, kind = AssetKind.AUDIO) }
            return renderBlocks(render(setOf(11, 12) + sounds.toSet(), sound = plan), scenes, files, voices).map {
                assertEquals(null, it.sceneNo)
                if ("고른 음성과 다릅니다" in it.reason) "MISSING" else "STRAY".also { _ -> assertTrue("어떤 소리" in it.reason, it.reason) }
            }
        }
        assertEquals(emptyList<String>(), reasons(confirmed, 31, 32))
        assertEquals(emptyList<String>(), reasons(confirmed, 31, 32, 21, plan = true))
        assertEquals(listOf("MISSING"), reasons(confirmed, 31))
        assertEquals(listOf("STRAY"), reasons(confirmed, 31, 32, 33))
        assertEquals(setOf("MISSING", "STRAY"), reasons(confirmed, 31, 33).toSet())
        // 음악과 섞이거나, 장면 영상의 목소리를 쓰는 제작이어도 같다
        assertEquals(listOf("STRAY"), reasons(confirmed, 31, 32, 21, 33, plan = true))
        assertEquals(listOf("STRAY"), reasons(emptySet(), 31))
        // 어떤 음성인지 몰라 부르는 쪽이 이미 막았다
        assertEquals(emptyList<String>(), reasons(null, 33))
    }

    /** 이유는 화면에 그대로 나온다. 원인마다 할 일이 다르고 코드의 이름은 넣지 않는다. */
    @Test
    fun `every cause is told apart in plain words`() {
        val files = listOf(
            file(12, SourceMode.MOCK, RightsStatus.NOT_PUBLISHABLE), file(13, rights = RightsStatus.REVIEW_REQUIRED),
            file(14, rights = RightsStatus.NOT_PUBLISHABLE), file(21, kind = AssetKind.AUDIO),
        )
        val found = renderBlocks(render(setOf(11, 12, 13, 14, 21), mock = true), scenes(11, 12, 13, 14, null), files) +
            renderBlocks(render(inputs = null), scenes, emptyList())
        assertEquals(listOf(null, null, null, 1, 2, 3, 4, null), found.map { it.sceneNo })
        assertEquals(found.size, found.map { it.reason }.toSet().size)
        assertEquals(emptyList<String>(), found.map { it.reason }.filter { Regex("[A-Za-z_#]").containsMatchIn(it) })
        // 반려하기 전과 뒤에 모두 나온다. 반려한 뒤에는 다시 반려할 수 없다
        assertTrue("아직 반려하지 않았으면" in found.last().reason, found.last().reason)
    }

    /** 영상은 권리 기록으로 판정한다. 파일에는 언제나 반대의 상태가 적혀 있어, 그것을 보면 시험이 깨진다. */
    private fun renderBlocks(
        render: FinishedRender, scenes: List<SceneVideo>, files: List<RenderInput>, voices: Set<UUID>? = emptySet(),
        reported: Set<UUID> = emptySet(), expired: Set<Int> = emptySet(), approved: Boolean = false,
    ): List<RenderBlock> {
        val (videos, sounds) = files.partition { it.kind == AssetKind.VIDEO }
        val blockers = videos.mapNotNull { video ->
            val reason = when (video.rightsStatus) {
                RightsStatus.NOT_PUBLISHABLE -> AssetRightsBlockReason.NOT_PUBLISHABLE
                RightsStatus.REVIEW_REQUIRED -> AssetRightsBlockReason.UNCONFIRMED
                RightsStatus.CLEARED -> AssetRightsBlockReason.EXPIRED.takeIf { expired.any { n -> id(n) == video.assetId } }
            }
            reason?.let { AssetRightsBlocker(video.assetId, it, expiredAt = null) }
        }
        val stored = videos.map {
            val opposite = if (it.rightsStatus == RightsStatus.CLEARED) RightsStatus.NOT_PUBLISHABLE else RightsStatus.CLEARED
            RenderInput(it.assetId, it.kind, it.objectKey, it.sha256, it.sizeBytes, it.durationMs, it.sourceMode, opposite)
        }
        val contents = RenderFiles(stored + sounds, AssetRightsReport(blockers, emptyList(), emptyList()))
        return renderBlocks(render, scenes, contents, voices, reported, approved)
    }

    private fun numbers(render: FinishedRender, scenes: List<SceneVideo>, files: List<RenderInput>) =
        renderBlocks(render, scenes, files).map { it.sceneNo }

    private fun render(inputs: Set<Int>? = setOf(11, 12), mock: Boolean = false, sound: Boolean = false) = FinishedRender(
        id(1), id(999), id(2), id(3), "a".repeat(64), 1, 9_000, mock, "b".repeat(64),
        if (sound) RecordedSoundPlan("${id(5)}", id(5), setOf(id(21), id(22))) else null, inputs?.map(::id)?.toSet(), Instant.EPOCH,
    )

    private fun FinishedRender.with(soundPlan: RecordedSoundPlan?) = FinishedRender(
        id, channelId, productionId, assetId, sha256, sizeBytes, durationMs, mock, timelineSha256, soundPlan, inputIds, createdAt,
    )

    /** 장면마다 연결한 영상. null 이면 연결하지 않았다. */
    private fun scenes(vararg clips: Int?) = clips.mapIndexed { index, clip -> SceneVideo(index + 1, clip?.let(::id)) }

    private fun file(
        n: Int, mode: SourceMode = SourceMode.MANUAL_IMPORT, rights: RightsStatus = RightsStatus.CLEARED, kind: AssetKind = AssetKind.VIDEO,
    ) = RenderInput(id(n), kind, FinalKey(id(999), id(n), "mp4"), "a".repeat(64), 1, 5_000, mode, rights)
}
