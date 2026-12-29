package foundry.domainlayer.prompt.application.service

import foundry.domainlayer.prompt.domain.model.PromptInput
import foundry.domainlayer.prompt.domain.model.PromptTemplate
import foundry.domainlayer.prompt.domain.model.PromptText
import foundry.global.error.UnprocessableRequestException
import foundry.global.error.VersionConflictException
import foundry.support.MemoryPrompts
import foundry.support.testStyle
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

/** 미리보기와 보내기가 함께 쓰는 치환과 거절 이유. */
class PromptComposerTest {
    private val channel = UUID.randomUUID()
    private val prompts = MemoryPrompts()

    @Test
    fun `channel variables come from the style and the production settings`() {
        val body = "{{주제}}|{{채널_말투}}|{{채널_시청자}}|{{채널_피할표현}}|{{채널_목표길이}}|{{채널_장면수}}"
        val template = prompts.add(channel, body)
        assertEquals("달|친근한 존댓말|퇴근길 직장인|- 충격\n- 무조건|45|8", compose(template, mapOf("주제" to "달")).text)
        prompts.style = testStyle.copy(avoid = emptyList())
        assertEquals("달|친근한 존댓말|퇴근길 직장인|없음|45|8", compose(template, mapOf("주제" to "달")).text)
    }

    @Test
    fun `every variable that cannot be filled is named at once`() {
        prompts.style = null
        val template = prompts.add(channel, "{{주제}} {{근거}} {{채널_말투}} {{채널_피할표현}} {{채널_목표길이}}")
        val given = mapOf("주제" to "달", "비밀" to "값", "채널_목표길이" to "60")
        val names = setOf("근거", "비밀", "채널_말투", "채널_피할표현", "채널_목표길이")
        val refused = refusal { compose(template, given) }
        assertEquals(names.map { "variables/$it" }.toSet(), refused.reasons.keys)
        assertEquals("채널 말투를 먼저 정합니다", refused.reasons["variables/채널_말투"])
        assertEquals("채널 설정에서 채우는 변수입니다", refused.reasons["variables/채널_목표길이"])
        assertFalse("값" in refused.message.orEmpty(), refused.message)
        assertEquals(refused.reasons, refusal { prompts.composer.preview(template, given) }.reasons)
        // 말투를 쓰지 않는 템플릿은 말투 없이 채운다
        assertEquals("45초", compose(prompts.add(channel, "{{채널_목표길이}}초")).text)
    }

    @Test
    fun `filled text has the limit of a message`() {
        val template = prompts.add(channel, "{{a}}{{b}}")
        val half = "\uD83C\uDFAC".repeat(5000)
        assertEquals(half + half, compose(template, mapOf("a" to half, "b" to half)).text)
        val tooLong = mapOf("a" to half, "b" to half + "가")
        assertEquals(setOf("variables"), refusal { compose(template, tooLong) }.reasons.keys)
        assertEquals(setOf("variables"), refusal { prompts.composer.preview(template, tooLong) }.reasons.keys)
    }

    /** 만든 뒤에 재면 요청 하나가 수십 MB 를 쓴다. */
    @Test
    fun `length is counted before the text is made`() {
        val text = PromptText("{{a}}".repeat(1200))
        val value = mapOf("a" to "\uD83C\uDFAC".repeat(5000))
        assertEquals(6_000_000, text.filledLength(value))
        assertEquals(setOf("variables"), refusal { compose(prompts.add(channel, "{{a}}".repeat(1200)), value) }.reasons.keys)
        val mixed = PromptText("앞\uD83C\uDFAC {{a}} {{ 나 }}뒤{{a}}")
        val values = mapOf("a" to "\uD83C\uDFAC달", "나" to "")
        assertEquals(mixed.fill(values).let { it.codePointCount(0, it.length) }, mixed.filledLength(values))
    }

    @Test
    fun `text that differs from the preview is a conflict`() {
        val template = prompts.add(channel, "{{채널_말투}}")
        val seen = prompts.composer.preview(template, emptyMap())
        assertEquals(seen.text, compose(template, textHash = seen.textHash).text)
        prompts.style = testStyle.copy(tone = "딱딱한 말투")
        assertThrows(VersionConflictException::class.java) { compose(template, textHash = seen.textHash) }
        assertEquals("딱딱한 말투", compose(template).text)
    }

    @Test
    fun `template of another channel looks like a missing one`() {
        val foreign = prompts.add(UUID.randomUUID(), "글")
        val mine = prompts.add(channel, "글")
        val reasons = listOf(foreign.summary.id to 1, UUID.randomUUID() to 1, mine.summary.id to 2).map { (id, version) ->
            refusal { prompts.composer.compose(channel, PromptInput(id, version, emptyMap(), null)) }.reasons
        }
        assertEquals(setOf("templateId"), reasons.toSet().single().keys)
        val archived = prompts.add(channel, "글", archived = true)
        assertTrue("templateId" in refusal { compose(archived) }.reasons)
        assertEquals(setOf("templateId"), refusal { prompts.composer.preview(archived, emptyMap()) }.reasons.keys)
    }

    private fun compose(template: PromptTemplate, variables: Map<String, String> = emptyMap(), textHash: String? = null) =
        prompts.composer.compose(channel, PromptInput(template.summary.id, 1, variables, textHash))

    private fun refusal(action: () -> Unit) = assertThrows(UnprocessableRequestException::class.java) { action() }
}
