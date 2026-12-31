package foundry.support

import foundry.domainlayer.content.domain.model.RevisionDraft
import foundry.domainlayer.content.domain.model.SceneDraft
import java.util.UUID

/** 장면 둘짜리 내용. 첫 장면은 이미지, 둘째 장면은 영상 프롬프트만 있다. */
val sampleDraft = RevisionDraft(
    title = "인터넷은 바다 밑으로 지나간다",
    scenes = listOf(
        SceneDraft(
            durationMs = 5000,
            narration = "우리가 쓰는 인터넷의 대부분은 바다 밑 케이블로 오갑니다.",
            caption = "인터넷의 대부분은\n바다 밑으로 지나갑니다",
            imagePrompt = "undersea fiber optic cable on the ocean floor, clean illustration, no text",
        ),
        SceneDraft(
            durationMs = 7000,
            narration = "케이블이 끊어지면 수리선이 나가 끌어올려 다시 잇습니다.",
            caption = "끊어지면 수리선이\n끌어올려 다시 잇습니다",
            videoPrompt = "cable repair ship lifting a cable from the sea, slow motion, no text",
        ),
    ),
)

/** [index] 번째 장면만 바꾼 내용. */
fun RevisionDraft.withScene(index: Int, change: SceneDraft.() -> SceneDraft): RevisionDraft =
    copy(scenes = scenes.mapIndexed { i, scene -> if (i == index) scene.change() else scene })

/** 장면마다 그림과 영상의 문구가 모두 있는 [sampleDraft]. */
fun scenePromptDraft(): RevisionDraft = sampleDraft.copy(
    title = "제목 ${UUID.randomUUID()}",
    scenes = sampleDraft.scenes.mapIndexed { index, scene ->
        scene.copy(imagePrompt = "picture ${index + 1}", videoPrompt = "motion ${index + 1}")
    },
)
