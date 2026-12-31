package foundry.domainlayer.speech.domain.model

import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.global.hash.stableHash

/** 우리 ID 에서 Chirp 3 HD 의 음색 이름으로. 어댑터도 이 목록만 받는다. */
internal val CHIRP_VOICES: Map<String, String> = listOf(
    "Achernar", "Achird", "Algenib", "Algieba", "Alnilam", "Aoede", "Autonoe", "Callirrhoe", "Charon", "Despina",
    "Enceladus", "Erinome", "Fenrir", "Gacrux", "Iapetus", "Kore", "Laomedeia", "Leda", "Orus", "Pulcherrima",
    "Puck", "Rasalgethi", "Sadachbia", "Sadaltager", "Schedar", "Sulafat", "Umbriel", "Vindemiatrix", "Zephyr",
    "Zubenelgenubi",
).associateBy { "chirp3-hd-${it.lowercase()}" }

/**
 * 음색 ID 가 정하는 공급사와 모델. 어댑터가 `prepare` 에서 답하는 값과 같아야 만든 음성을 줄에서 찾는다.
 * [commercialUse] 는 지금 요금제로 만든 음성의 판정이다(ADR-039). 요금제가 바뀌면 표를 고치고, 이미 만든 음성은 그대로다.
 */
data class SpeechVoice(
    val id: String,
    val provider: String,
    val model: String,
    val sourceMode: SourceMode,
    val commercialUse: Boolean,
) {
    /** 같은 채널에서 키가 같으면 같은 음성이다. 재료나 순서를 바꾸면 접두어를 올린다. 그러면 모든 줄을 새로 만든다. */
    fun lineKey(spokenText: String): String =
        stableHash("narration-line-v1", provider, model, sourceMode.name, "$commercialUse", id, spokenText)

    companion object {
        private val VOICES = buildList {
            add(SpeechVoice("fake-ko", "FAKE", "fake", SourceMode.MOCK, commercialUse = false))
            CHIRP_VOICES.keys.forEach { add(SpeechVoice(it, "GOOGLE", "chirp3-hd", SourceMode.OFFICIAL_API, commercialUse = true)) }
        }.associateBy { it.id }

        /** 표에 없으면 null. 다른 음색으로 대신하지 않는다. */
        fun find(id: String): SpeechVoice? = VOICES[id]
    }
}
