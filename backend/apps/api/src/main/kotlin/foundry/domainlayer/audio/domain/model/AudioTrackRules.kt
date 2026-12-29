package foundry.domainlayer.audio.domain.model

import java.text.Normalizer

/** 분위기의 이름. 계획이 글자 그대로 비교해 고른다. */
val MOOD = Regex("[a-z0-9]+(-[a-z0-9]+)*")
const val MOOD_MAX_LENGTH = 32

/** 효과음은 짧은 소리만 받는다. 길면 다음 장면의 음성을 가린다. */
const val EFFECT_MAX_MS = 5_000

/** 종류에 맞지 않는 필드와 그 이유. 문제가 없으면 비어 있다. */
fun NewAudioTrack.problems(): Map<String, String> = buildMap {
    fun check(name: String, value: Any?, owner: AudioTrackKind, required: Boolean = true) {
        if (kind != owner && value != null) put(name, "$owner 에만 적습니다")
        if (kind == owner && value == null && required) put(name, "$owner 에 필요합니다")
    }
    check("mood", mood, AudioTrackKind.MUSIC)
    check("bpm", bpm, AudioTrackKind.MUSIC, required = false)
    check("loudnessLufs", loudnessLufs, AudioTrackKind.MUSIC)
    check("effectPurpose", effectPurpose, AudioTrackKind.EFFECT)
}

/** 판정에 맞지 않는 필드와 그 이유. 문제가 없으면 비어 있다. */
fun NewRights.problems(): Map<String, String> = buildMap {
    val cleared = decision == RightsDecision.CLEARED
    fun check(name: String, value: Any?, required: Boolean) {
        if (!cleared && value != null) put(name, "CLEARED 에만 적습니다")
        if (cleared && value == null && required) put(name, "CLEARED 에 필요합니다")
    }
    check("licenseName", licenseName, required = true)
    check("source", source, required = true)
    check("evidenceAssetId", evidenceAssetId, required = true)
    check("attributionText", attributionText, required = false)
    check("expiresAt", expiresAt, required = false)
    // 같은 문구는 한 번만 적는다. 눈에 같은 글자가 다른 문구로 남지 않게 한다
    if (cleared && attributionText?.let { Normalizer.isNormalized(it, Normalizer.Form.NFC) } == false) {
        put("attributionText", "NFC 로 정규화한 글자여야 합니다")
    }
}
