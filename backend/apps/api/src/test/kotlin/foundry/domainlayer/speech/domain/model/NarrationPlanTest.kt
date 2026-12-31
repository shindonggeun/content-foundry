package foundry.domainlayer.speech.domain.model

import foundry.domainlayer.speech.adapter.out.fake.FakeSpeech
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.util.UUID

/** 장면을 줄로 나누는 규칙. */
class NarrationPlanTest {
    private val voice = checkNotNull(SpeechVoice.find("fake-ko"))
    private val dictionary = PronunciationDictionary(mapOf("API" to "에이피아이", "★" to "별"))

    @Test
    fun `equal line counts are paired in order across scenes`() {
        val scenes = listOf(scene(1, " API\n두 줄 \n셋째", "API는\n둘\n셋"), scene(2, "끝", "끝입니다"))
        val expected = listOf(
            line(1, scenes[0], " API", "API는", "에이피아이는"), line(2, scenes[0], "두 줄 ", "둘"),
            line(3, scenes[0], "셋째", "셋"), line(4, scenes[1], "끝", "끝입니다"),
        )
        assertEquals(expected, plan(scenes))
    }

    @Test
    fun `a caption of at most two lines reads the whole narration when the counts differ`() {
        val whole = "하나\n둘\nAPI"
        val scenes = listOf(scene(1, "자막\n두 줄", whole), scene(2, "한 줄", "하나\n둘"), scene(3, "두\n줄", "하나"))
        val expected = listOf(
            line(1, scenes[0], "자막\n두 줄", whole, "하나\n둘\n에이피아이"), line(2, scenes[1], "한 줄", "하나\n둘"),
            line(3, scenes[2], "두\n줄", "하나"),
        )
        assertEquals(expected, plan(scenes))
    }

    @Test
    fun `lengths count code points`() {
        // 이모지는 UTF-16 으로 둘이지만 한 글자다
        val caption = "😀".repeat(22)
        val longest = "가" + "😀".repeat(597)
        assertEquals(60_000, FakeSpeech().durationMs(longest))
        assertEquals(1, plan(listOf(scene(1, caption, longest))).size)
        assertEquals(1, plan(listOf(scene(1, "$caption\n$caption", "가"))).size)
        assertEquals(
            listOf(NarrationProblem(1, 1, TOO_WIDE), NarrationProblem(1, 1, TOO_LONG), NarrationProblem(2, 1, "읽는 문구는 1~1000자입니다")),
            problems(scene(1, "$caption😀", "$longest😀"), scene(2, "가", "가".repeat(1001))),
        )
    }

    @Test
    fun `every problem of every scene is reported at once`() {
        val wide = "가".repeat(23)
        assertEquals(
            listOf(
                NarrationProblem(1, 2, TOO_WIDE), NarrationProblem(1, 3, "자막에 빈 줄이 있습니다"),
                NarrationProblem(1, 1, "읽기에 빈 줄이 있습니다"),
                NarrationProblem(1, 3, "읽을 글자나 숫자가 없습니다"),
                NarrationProblem(3, 1, TOO_WIDE), NarrationProblem(3, null, "자막 1줄과 읽기 2줄을 짝지을 수 없습니다"),
                NarrationProblem(4, null, "자막 3줄과 읽기 1줄을 짝지을 수 없습니다"),
                // 줄 수가 달라 한 항목으로 읽더라도 빈 줄은 받지 않는다
                NarrationProblem(5, 2, "읽기에 빈 줄이 있습니다"),
                NarrationProblem(6, null, "읽을 글자나 숫자가 없습니다"),
                NarrationProblem(7, 1, "자막의 정규화 형식이 잘못됐습니다"), NarrationProblem(7, 1, "읽는 문구가 잘못됐습니다"),
            ),
            problems(
                scene(1, "좋음\n$wide\n　", " \n좋음\n…!"), scene(2, "좋음", "좋음"), scene(3, wide, "하나\n둘"),
                scene(4, "하나\n둘\n셋", "하나"), scene(5, "하나", "하나\n\n둘"), scene(6, "하나", "!\n?"),
                scene(7, "e\u0301", "e\u0301"),
            ),
        )
    }

    @Test
    fun `the dictionary is checked after it is applied`() {
        val grown = "API".padEnd(598, '가')
        assertEquals(1, plan(listOf(scene(1, "하나", grown)), PronunciationDictionary()).size)
        assertEquals(
            listOf(NarrationProblem(1, 2, TOO_LONG), NarrationProblem(2, null, TOO_LONG)),
            problems(scene(1, "하나\n둘", "하나\n$grown"), scene(2, "하나", "${grown.dropLast(2)}\n가")),
        )
        // 원문이 길어도 읽는 문구가 짧아지면 읽는다
        val shorter = PronunciationDictionary(mapOf("가나다라" to "가"))
        assertEquals("가".repeat(200), plan(listOf(scene(1, "하나", "가나다라".repeat(200))), shorter).single().spokenText)
        // 기호뿐인 줄도 사전이 읽기를 주면 읽는다
        assertEquals("별", plan(listOf(scene(1, "★", "★"))).single().spokenText)
    }

    /** 한 글자를 천 글자로 읽는 사전이면 편마다 수백 MB 가 된다. 넘은 것을 안 뒤에는 더 바꾸지 않는다. */
    @Test
    fun `a dictionary that grows the text is stopped early`() {
        val grows = PronunciationDictionary(mapOf("!" to "\uD83D\uDE00".repeat(1000)))
        // 598자를 UTF-16 으로 잰 1196 을 넘긴 첫 치환에서 멈춘다
        assertEquals(2000, grows.applyTo("!".repeat(1000), enough = 1196).length)
        assertEquals(2000, grows.applyTo("!", enough = 2000).length)
        val scenes = List(60) { scene(it + 1, "하나", "가" + "!".repeat(999)) }
        val rejected = assertThrows(NarrationPlanRejectedException::class.java) { plan(scenes, grows) }
        assertEquals(List(60) { NarrationProblem(it + 1, 1, TOO_LONG) }, rejected.problems)
    }

    @Test
    fun `a script has at most two hundred lines`() {
        fun scenes(last: Int) = List(5) { index ->
            val lines = List(if (index == 4) last else 40) { "줄" }.joinToString("\n")
            scene(index + 1, lines, lines)
        }
        assertEquals((1..200).toList(), plan(scenes(40)).map { it.lineNo })
        assertEquals(
            listOf(NarrationProblem(null, null, "대본 전체는 200줄까지입니다. 지금 201줄입니다")),
            problems(*scenes(41).toTypedArray()),
        )
    }

    /** 값이 바뀌면 같은 계획을 다시 저장한다. */
    @Test
    fun `the input hash is fixed and ignores the dictionary version`() {
        fun line(display: String = "안녕", spoken: String = "안녕하세요 😀", scene: Long = 1) =
            NarrationLine.of(1, UUID(0, scene), display, spoken, spoken, voice)
        val line = line()
        val track = NarrationTrack(UUID.randomUUID(), UUID.randomUUID(), UUID(0, 10), voice.id, 1, listOf(line))
        assertEquals("521f7aeb79f0971fd8d011e869d1b38f5efcd3c022afa357bc6b0823f4ee3a96", track.inputHash)
        assertEquals(track.inputHash, track.copy(id = UUID.randomUUID(), dictionaryVersion = 2).inputHash)
        val others = listOf(
            track.copy(scriptApprovalId = UUID(0, 11)), track.copy(voiceId = "other"), track.copy(lines = listOf(line, line)),
            track.copy(lines = listOf(line("안녕!"))), track.copy(lines = listOf(line(scene = 2))),
            track.copy(lines = listOf(line(spoken = "안녕"))),
        )
        assertEquals(7, (others + track).map { it.inputHash }.toSet().size)
    }

    private fun scene(seq: Int, caption: String, narration: String) = NarrationScene(UUID(0, seq.toLong()), seq, caption, narration)

    private fun line(no: Int, scene: NarrationScene, display: String, narration: String, spoken: String = narration) =
        NarrationLine.of(no, scene.id, display, narration, spoken, voice)

    private fun plan(scenes: List<NarrationScene>, dictionary: PronunciationDictionary = this.dictionary) =
        planNarration(scenes, dictionary, voice)

    private fun problems(vararg scenes: NarrationScene): List<NarrationProblem> =
        assertThrows(NarrationPlanRejectedException::class.java) { plan(scenes.toList()) }.problems

    private companion object {
        const val TOO_WIDE = "자막은 한 줄에 1~22자, 최대 두 줄입니다"
        const val TOO_LONG = "발음 사전을 적용한 문구가 598자를 넘어 음성이 60초를 넘습니다"
    }
}
