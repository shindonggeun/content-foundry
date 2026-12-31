package foundry.domainlayer.render.domain.model

import foundry.domainlayer.asset.domain.model.AssetKind
import foundry.domainlayer.asset.domain.model.RightsStatus
import foundry.domainlayer.channel.domain.model.VideoTool
import foundry.domainlayer.production.domain.model.ProductionScene
import foundry.domainlayer.production.domain.model.SceneClip
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.storage.domain.model.FinalKey
import foundry.support.TimelineSamples.id
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.time.Instant

/** P3-56: 완성본에 든 파일 때문에 승인할 수 없는 이유. 완성본에는 11번과 12번 영상이 들었다. */
class RenderBlocksTest {
    private val render = render()
    private val scenes = scenes(11, 12)
    private val cleared = listOf(file(11), file(12))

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
        for (used in listOf(null, file(12, rights = RightsStatus.NOT_PUBLISHABLE))) {
            assertEquals(listOf(null, null), numbers(render, relinked, listOfNotNull(file(11), used)))
        }
        // 장면에 없는 파일은 가리킬 곳이 없어 같은 이유를 되풀이하지 않는다
        val unchecked = listOf(11, 12).map { file(it, rights = RightsStatus.REVIEW_REQUIRED) }
        assertEquals(listOf(null, null), numbers(render, scenes(13, 14), unchecked))
    }

    @Test
    fun `a video whose scenes changed is blocked as a whole`() {
        for (changed in listOf(scenes(11, null), scenes(11, 11), scenes(11, 12, 13))) {
            assertEquals(listOf(null), numbers(render, changed, cleared))
        }
    }

    /** 줄 음성과 음원은 장면에 연결하지 않는다. 그래도 권리는 본다. */
    @Test
    fun `a sound in the video is not a changed scene`() {
        val spoken = render(inputs = setOf(11, 12, 21))
        assertEquals(emptyList<Int?>(), numbers(spoken, scenes, cleared + file(21, kind = AssetKind.AUDIO)))
        val unchecked = file(21, rights = RightsStatus.REVIEW_REQUIRED, kind = AssetKind.AUDIO)
        assertEquals(listOf(null), numbers(spoken, scenes, cleared + unchecked))
    }

    /** 소리 계획의 값이 비었거나 ID 가 아니어도 소리가 들어갔을 수 있다. */
    @Test
    fun `a mock video, added sound and unknown files are blocked as a whole`() {
        assertEquals(listOf(null), numbers(render(mock = true), scenes, cleared))
        for (plan in listOf("${id(5)}", "null", "")) assertEquals(listOf(null), numbers(render(soundPlanId = plan), scenes, cleared), plan)
        assertEquals(listOf(null), numbers(render(inputs = null), scenes, emptyList()))
    }

    /** 이유는 화면에 그대로 나온다. 원인마다 할 일이 다르고 코드의 이름은 넣지 않는다. */
    @Test
    fun `every cause is told apart in plain words`() {
        val files = listOf(
            file(12, SourceMode.MOCK, RightsStatus.NOT_PUBLISHABLE), file(13, rights = RightsStatus.REVIEW_REQUIRED),
            file(14, rights = RightsStatus.NOT_PUBLISHABLE),
        )
        val found = renderBlocks(render(setOf(11, 12, 13, 14), mock = true, "${id(5)}"), scenes(11, 12, 13, 14, null), files) +
            renderBlocks(render(inputs = null), scenes, emptyList())
        assertEquals(listOf(null, null, null, 1, 2, 3, 4, null), found.map { it.sceneNo })
        assertEquals(found.size, found.map { it.reason }.toSet().size)
        assertEquals(emptyList<String>(), found.map { it.reason }.filter { Regex("[A-Za-z_#]").containsMatchIn(it) })
    }

    private fun numbers(render: FinishedRender, scenes: List<ProductionScene>, files: List<RenderInput>) =
        renderBlocks(render, scenes, files).map { it.sceneNo }

    private fun render(inputs: Set<Int>? = setOf(11, 12), mock: Boolean = false, soundPlanId: String? = null) = FinishedRender(
        id(1), id(999), id(2), id(3), "a".repeat(64), 1, 9_000, mock, "b".repeat(64), soundPlanId, inputs?.map(::id)?.toSet(), Instant.EPOCH,
    )

    /** 장면마다 연결한 영상. null 이면 연결하지 않았다. */
    private fun scenes(vararg clips: Int?) = clips.mapIndexed { index, clip ->
        ProductionScene(
            id(index + 1), index + 1, 5_000, "자막", "내레이션",
            clip?.let { SceneClip(id(it), voiceChecked = true, VideoTool.MUSE, visibleWatermark = false, 720, 1280, 5_000) },
            imagePrompt = null, videoPrompt = null,
        )
    }

    private fun file(
        n: Int, mode: SourceMode = SourceMode.MANUAL_IMPORT, rights: RightsStatus = RightsStatus.CLEARED, kind: AssetKind = AssetKind.VIDEO,
    ) = RenderInput(id(n), kind, FinalKey(id(999), id(n), "mp4"), "a".repeat(64), 1, 5_000, mode, rights)
}
