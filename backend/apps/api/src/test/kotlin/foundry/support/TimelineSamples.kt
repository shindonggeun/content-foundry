package foundry.support

import foundry.domainlayer.asset.domain.model.AssetKind
import foundry.domainlayer.asset.domain.model.RightsStatus
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.render.domain.model.FinalScene
import foundry.domainlayer.render.domain.model.RenderInput
import foundry.domainlayer.speech.domain.model.CaptionCue
import foundry.domainlayer.speech.domain.model.NarrationAudio
import foundry.domainlayer.speech.domain.model.NarrationTiming
import foundry.domainlayer.speech.domain.model.TimedCaption
import foundry.domainlayer.speech.domain.model.TimedScene
import foundry.domainlayer.storage.domain.model.FinalKey
import java.util.UUID

/** 완성본 타임라인 시험의 장면과 파일. ID 는 번호로 정해 fixture 와 견줄 수 있다. */
object TimelineSamples {
    fun id(n: Int) = UUID(0, n.toLong())

    fun scene(
        n: Int, approvedMs: Int, caption: String, visual: RenderInput?, voiceChecked: Boolean = false, narration: String = caption,
    ) = FinalScene(id(n), approvedMs, caption, narration, visual, voiceChecked)

    fun clip(n: Int, durationMs: Int) = file(n, AssetKind.VIDEO, "mp4", durationMs)

    fun image(n: Int) = file(n, AssetKind.IMAGE, "png", null)

    fun file(n: Int, kind: AssetKind, extension: String, durationMs: Int?) = RenderInput(
        id(n), kind, FinalKey(id(999), id(n), extension), "a".repeat(64), 1, durationMs, SourceMode.MANUAL_IMPORT, RightsStatus.REVIEW_REQUIRED,
    )

    fun voice(n: Int, durationMs: Int, commercialUse: Boolean = true) = NarrationAudio(
        "line-$n", "fake-ko", "말", SourceMode.OFFICIAL_API, commercialUse, id(n), durationMs, "b".repeat(64), RightsStatus.CLEARED,
    )

    /** 장면 1(0~2,069ms)과 2(2,069~3,093ms)에 줄 음성을 하나씩 넣는다. 둘째 음성은 상업 이용이 안 된다. */
    fun narration() = NarrationTiming(
        listOf(
            TimedCaption(CaptionCue(1, 0, 2_069, "바다 밑\n케이블"), voice(21, 2_035)),
            TimedCaption(CaptionCue(2, 2_069, 3_093, "끝"), voice(22, 990, commercialUse = false)),
        ),
        listOf(TimedScene(id(1), 0, 2_069, 5_000), TimedScene(id(2), 2_069, 3_093, 1_000)),
    )

    fun clipVoiceScenes() = listOf(
        scene(1, 5_000, "바다 밑\n케이블", clip(11, 5_400), voiceChecked = true),
        // 자막 세 줄은 한 화면에 들어가지 않아 읽기의 글자 수(4, 2, 2)대로 나눈다
        scene(2, 4_000, "수리선\n도착\n끝", clip(12, 4_000), voiceChecked = true, narration = "수리선이\n도착\n끝."),
    )
}
