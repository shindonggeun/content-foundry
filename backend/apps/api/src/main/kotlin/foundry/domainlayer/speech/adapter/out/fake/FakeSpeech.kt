package foundry.domainlayer.speech.adapter.out.fake

import foundry.domainlayer.speech.application.port.out.SpeechPort

/** 시간 계산 시험용. 한 구간에 200ms와 유니코드 코드 포인트마다 100ms를 배정한다. */
class FakeSpeech : SpeechPort {
    override fun durationMs(spokenText: String): Int =
        200 + 100 * spokenText.codePointCount(0, spokenText.length)
}
