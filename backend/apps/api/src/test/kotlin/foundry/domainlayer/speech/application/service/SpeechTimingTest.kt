package foundry.domainlayer.speech.application.service

import foundry.domainlayer.speech.adapter.out.fake.FakeSpeech
import foundry.domainlayer.speech.domain.model.CaptionCue
import foundry.domainlayer.speech.domain.model.CaptionTarget
import foundry.domainlayer.speech.domain.model.SpeechSegment
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class SpeechTimingTest {
    private val first = SpeechSegment(1, " API\n호출 ", "에이피아이")
    private val second = SpeechSegment(2, "2초", "두 초")
    private val script = listOf(first, second)
    private val target = CaptionTarget(1300)

    private fun rejects(block: () -> Unit) {
        assertThrows(IllegalArgumentException::class.java) { block() }
    }

    @Test
    fun `읽는 문구의 길이와 쉼으로 시각을 정하고 승인 문구를 그대로 둔다`() {
        val expected = listOf(CaptionCue(1, 0, 700, " API\n호출 "), CaptionCue(2, 800, 1300, "2초"))
        repeat(2) {
            assertEquals(expected, SpeechTiming(FakeSpeech()).preview(script, target, 100))
        }
        assertEquals(300, FakeSpeech().durationMs("😀"))
    }

    @Test
    fun `읽는 문구가 바뀐 줄만 다시 요청하고 뒤의 자막을 이동한다`() {
        val calls = mutableListOf<String>()
        val timing = SpeechTiming { text ->
            calls.add(text)
            if (text == "호출") 300 else 600
        }
        timing.preview(script, target)
        val edited = listOf(first.copy(spokenText = "호출"), second.copy(displayText = "2 s"))
        val cues = timing.preview(edited, target, 100)
        assertEquals(listOf("에이피아이", "두 초", "호출"), calls)
        assertEquals(CaptionCue(2, 400, 1000, "2 s"), cues.last())
    }

    @Test
    fun `실패한 계산은 직전 성공 결과를 덮어쓰지 않는다`() {
        var calls = 0
        val timing = SpeechTiming {
            calls++
            600
        }
        timing.preview(script, target)
        val edited = listOf(first.copy(spokenText = "호출"), second)
        rejects { timing.preview(edited, target, 101) }
        timing.preview(script, target)
        assertEquals(3, calls)
        timing.preview(edited, target)
        assertEquals(4, calls)
    }

    @Test
    fun `비거나 번호가 누락 중복 역전된 대본은 음성 요청 전에 거부한다`() {
        val timing = SpeechTiming { error("호출 금지") }
        for (invalid in listOf(emptyList(), listOf(second), listOf(first, first), script.reversed())) {
            rejects { timing.preview(invalid, target) }
        }
        rejects { first.copy(seq = 0) }
    }

    @Test
    fun `자막 누락 교체 역전 겹침 음수 빈 구간 영상 초과를 거부한다`() {
        val a = CaptionCue(1, 0, 700, first.displayText)
        val b = CaptionCue(2, 700, 1300, second.displayText)
        target.validate(script, listOf(a, b))
        rejects { target.validate(script, listOf(a)) }
        rejects { target.validate(script, listOf(b, a)) }
        rejects { target.validate(script, listOf(a.copy(startMs = -1), b)) }
        val invalidCues = listOf(
            b.copy(seq = 1), b.copy(text = second.spokenText), b.copy(startMs = 699),
            b.copy(endMs = 700), b.copy(endMs = 699), b.copy(endMs = 1301),
            b.copy(startMs = 701, endMs = 702),
        )
        for (invalid in invalidCues) {
            rejects { target.validate(script, listOf(a, invalid)) }
        }
    }

    @Test
    fun `잘못된 음성 길이나 과도한 쉼을 잘라내지 않는다`() {
        for (length in listOf(-1, 0, 1301, Int.MAX_VALUE)) {
            rejects { SpeechTiming { length }.preview(listOf(first), target) }
        }
        val timing = SpeechTiming(FakeSpeech())
        rejects { timing.preview(script, target, 101) }
        for (gap in listOf(-1, 2001)) {
            rejects { timing.preview(script, CaptionTarget(5000), gap) }
        }
        assertEquals(3200, timing.preview(script, CaptionTarget(3200), 2000).last().endMs)
    }

    @Test
    fun `긴 대본은 정확히 60초까지 허용한다`() {
        val story = (1..20).map { SpeechSegment(it, "이야기 $it", "가".repeat(28)) }
        val timing = SpeechTiming(FakeSpeech())
        assertEquals(60000, timing.preview(story, CaptionTarget(60000, 120)).last().endMs)
        rejects { timing.preview(story, CaptionTarget(59999)) }
        rejects { CaptionTarget(60001) }
        rejects { CaptionTarget(0) }
        rejects { CaptionTarget(1000, 0) }
        rejects { CaptionTarget(1000, 121) }
    }

    @Test
    fun `승인 자막은 NFC 두 줄 줄당 22 코드 포인트까지 받는다`() {
        val line = "😀".repeat(22)
        first.copy(displayText = "$line\n$line", spokenText = "가".repeat(1000))
        for (text in listOf("", " ", "가\n", "가\n나\n다", line + "가", "가\r나", "가")) {
            rejects { first.copy(displayText = text) }
        }
        for (text in listOf("", " ", "가\t나", "가".repeat(1001))) {
            rejects { first.copy(spokenText = text) }
        }
    }
}
