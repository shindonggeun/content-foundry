package foundry.domainlayer.speech.application.port.out

/** 한 구간의 발음용 문구에 대응하는 음성 길이. 표시 문구나 자막 시각은 공급사가 결정하지 않는다. */
fun interface SpeechPort {
    fun durationMs(spokenText: String): Int
}
