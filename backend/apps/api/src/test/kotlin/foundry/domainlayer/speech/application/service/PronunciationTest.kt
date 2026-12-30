package foundry.domainlayer.speech.application.service

import foundry.domainlayer.speech.adapter.out.fake.FakeSpeech
import foundry.domainlayer.speech.domain.model.CaptionCue
import foundry.domainlayer.speech.domain.model.CaptionTarget
import foundry.domainlayer.speech.domain.model.PronunciationDictionary
import foundry.domainlayer.speech.domain.model.SpeechSegment
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class PronunciationTest {
    private val dictionary = PronunciationDictionary(mapOf("API" to "에이피아이", "Kafka" to "카프카"))

    @Test
    fun `자막의 공백과 줄바꿈은 보존하고 별도 내레이션이 있으면 그 문구에만 적용한다`() {
        val script = listOf(SpeechSegment(1, " API\n가"), SpeechSegment(2, "API", "Kafka"))
        val timing = SpeechTiming(FakeSpeech())
        val cues = timing.preview(script, CaptionTarget(1600), gapMs = 100, dictionary = dictionary)
        assertEquals(listOf(CaptionCue(1, 0, 1000, " API\n가"), CaptionCue(2, 1100, 1600, "API")), cues)
        assertEquals("Kafka", script.last().spokenText)
    }

    @Test
    fun `사전 변경으로 발음이 달라진 줄만 다시 요청하고 뒤의 자막도 이동한다`() {
        val calls = mutableListOf<String>()
        val fake = FakeSpeech()
        val timing = SpeechTiming { text -> calls.add(text); fake.durationMs(text) }
        val script = listOf(SpeechSegment(1, "API"), SpeechSegment(2, "Kafka"))
        val target = CaptionTarget(1200)
        assertEquals(700, timing.preview(script, target, dictionary = dictionary).last().startMs)
        val edited = PronunciationDictionary(mapOf("API" to "에이피", "Kafka" to "카프카"))
        val cues = timing.preview(script, target, dictionary = edited)
        assertEquals(listOf(CaptionCue(1, 0, 500, "API"), CaptionCue(2, 500, 1000, "Kafka")), cues)
        timing.preview(script, target, dictionary = edited)
        assertEquals(listOf("에이피아이", "카프카", "에이피"), calls)
    }

    @Test
    fun `긴 표기를 우선하고 치환 결과를 다시 읽지 않는다`() {
        val entries = mutableMapOf("API" to "Kafka", "API 서버" to "서버", "Kafka" to "카프카", "C++" to "씨플러스플러스")
        val rules = PronunciationDictionary(entries)
        entries.clear()
        val segment = SpeechSegment(1, "표시", "API 서버와 API는 Kafka를 써요. C++ API")
        assertEquals("서버와 Kafka는 카프카를 써요. 씨플러스플러스 Kafka", rules.applyTo(segment).spokenText)
    }

    @Test
    fun `대소문자 숫자 식별자와 등록하지 않은 단위를 보존한다`() {
        val segment = SpeechSegment(1, "API", "OpenAPI API2 API_KEY api 10GB 😀 (API)")
        assertEquals("OpenAPI API2 API_KEY api 10GB 😀 (에이피아이)", dictionary.applyTo(segment).spokenText)
        assertEquals(segment, PronunciationDictionary().applyTo(segment))
    }

    @Test
    fun `빈 표기 제어 문자와 정규화되지 않은 사전 항목을 거부한다`() {
        for (bad in listOf("", " ", "a\nb", "\u202E", "가", "가".repeat(1001))) {
            assertThrows(IllegalArgumentException::class.java) { PronunciationDictionary(mapOf(bad to "읽기")) }
            assertThrows(IllegalArgumentException::class.java) { PronunciationDictionary(mapOf("표기" to bad)) }
        }
    }

    @Test
    fun `뒤 구간의 치환 결과가 상한을 넘으면 음성 요청 전에 거절한다`() {
        val timing = SpeechTiming { error("호출 금지") }
        val script = listOf(SpeechSegment(1, "첫째"), SpeechSegment(2, "API API"))
        val rules = PronunciationDictionary(mapOf("API" to "가".repeat(500)))
        assertThrows(IllegalArgumentException::class.java) {
            timing.preview(script, CaptionTarget(60000), dictionary = rules)
        }
    }
}
