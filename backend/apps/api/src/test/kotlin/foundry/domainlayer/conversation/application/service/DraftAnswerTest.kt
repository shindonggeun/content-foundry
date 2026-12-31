package foundry.domainlayer.conversation.application.service

import foundry.global.error.UnprocessableRequestException
import foundry.support.Contracts
import foundry.support.sampleDraft
import foundry.support.toBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

/** P2-15: 답변 글에서 초안을 읽고 틀린 곳을 답변 속의 위치로 알린다. 객체 안의 규칙은 `DraftJsonTest` 가 본다. */
class DraftAnswerTest {
    private val scene = """{"durationMs":5000,"narration":"말","caption":"자막"}"""

    @Test
    fun `draft is read out of the text around it`() {
        assertEquals(sampleDraft, draftIn("결과입니다.\n```json\n${sampleDraft.toBody()}\n```\n도움이 되셨길!"))
        assertEquals("자막", sceneIn("장면입니다. $scene 끝").caption)
    }

    @Test
    fun `text without one object is refused as a whole`() {
        listOf("그냥 글", "", "$scene\n$scene", "```json\n[$scene]\n```", """{"title":"끊긴 답""").forEach { text ->
            listOf<(String) -> Any>(::draftIn, ::sceneIn).forEach { read ->
                assertEquals(setOf("answer"), problems { read(text) }.keys, text)
            }
        }
        assertEquals("3번째 줄에서 JSON 을 읽지 못했습니다", problems { draftIn("설명\n\n{\"title\":}") }["answer"])
    }

    /** 정규화하거나 다듬지 않는다. 출처가 가리키는 답변과 저장한 글이 같아야 한다. */
    @Test
    fun `wrong values are named inside the answer`() {
        val wrong = scene.replace("자막", "탭\\t")
        assertEquals(setOf("answer/scenes/1/caption"), problems { draftIn(draft(scene, wrong)) }.keys)
        assertEquals(setOf("answer/caption"), problems { sceneIn(wrong) }.keys)
        listOf("\u1100\u1161", "숨김\uDB40\uDC41", "방향\u202E").forEach {
            assertEquals(setOf("answer/title"), problems { draftIn(draft(scene).replace("제목", it)) }.keys)
        }
        assertEquals(setOf("answer/a~1b", "answer/title"), problems { draftIn("""{"a/b":1,"scenes":[$scene]}""") }.keys)
        assertEquals(setOf("answer"), problems { sceneIn(scene.dropLast(1) + ""","${"가".repeat(101)}":1}""") }.keys)
    }

    /** 모델이 예시를 그대로 따라 쓰면 저장된다. 예시와 한도가 스키마에서 어긋나지 않게 한다. */
    @ParameterizedTest
    @EnumSource(AnswerFormat::class, names = ["SCRIPT_DRAFT", "SCENE_DRAFT"])
    fun `output rule shows a draft that can be stored`(format: AnswerFormat) {
        val rule = outputRule(format)
        val schema = Contracts.read("script-draft.schema.json")
        val scene = schema.at("/\$defs/scene")
        val example = if (format == AnswerFormat.SCRIPT_DRAFT) draftIn(rule).scenes.single() else sceneIn(rule)
        assertEquals(5000, example.durationMs)
        val written = (findJsonObject(rule) as JsonSearch.Found).json
        val fields = if (format == AnswerFormat.SCRIPT_DRAFT) written["scenes"][0] else written
        assertEquals(scene["properties"].propertyNames().toSet(), fields.propertyNames().toSet())

        val limits = scene["properties"].values().map { it.path("maxLength").asInt(0) + it.path("maximum").asInt(0) } +
            if (format == AnswerFormat.SCRIPT_DRAFT) listOf("title/maxLength", "scenes/maxItems").map { schema.at("/properties/$it").asInt() } else emptyList()
        limits.forEach { assertTrue(Regex("(?<![0-9])$it(?![0-9])").containsMatchIn(rule), "$it: $rule") }
    }

    /** 예시는 그대로 읽히고, 스키마의 모든 필드와 한도와 유형을 알린다. */
    @Test
    fun `research rule shows claims that can be read`() {
        val rule = outputRule(AnswerFormat.RESEARCH_DRAFT)
        val evidence = researchDraftIn(rule).claims.single().evidence.single()
        assertTrue(evidence.quote.isNotBlank() && evidence.address != null)
        val schema = Contracts.read("research-draft.schema.json")
        val written = (findJsonObject(rule) as JsonSearch.Found).json
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.schema(schema), written))
        val claim = schema.at("/\$defs/claim/properties")
        val cited = schema.at("/\$defs/evidence/properties")
        assertEquals(claim.propertyNames().toSet(), written["claims"][0].propertyNames().toSet())
        assertEquals(cited.propertyNames().toSet(), written["claims"][0]["evidence"][0].propertyNames().toSet())
        val limits = listOf(
            schema.at("/properties/claims/maxItems"), claim.at("/evidence/maxItems"), claim.at("/statement/maxLength"),
            claim.at("/scope/maxLength"), cited.at("/quote/minLength"), cited.at("/quote/maxLength"),
        ).map { it.asInt() }
        val names = (claim.at("/type/enum").values() + cited.at("/relation/enum").values()).map { it.asString() }
        (limits + names + "원문을 열어 읽은 주소만").forEach { assertTrue(Regex("(?<![0-9A-Z])$it(?![0-9A-Z])").containsMatchIn(rule), "$it: $rule") }
        // 모델이 스스로 확인했다고 적으면 읽지 않는다
        val claimed = rule.replace("\"type\":\"FACT\"", "\"type\":\"FACT\",\"verificationStatus\":\"SUPPORTED\"")
        assertEquals(setOf("answer/claims/0/verificationStatus"), problems { researchDraftIn(claimed) }.keys)
    }

    private fun draft(vararg scenes: String) = """{"title":"제목","scenes":[${scenes.joinToString(",")}]}"""

    private fun problems(read: () -> Any): Map<String, String> =
        assertThrows(UnprocessableRequestException::class.java) { read() }.reasons
}
