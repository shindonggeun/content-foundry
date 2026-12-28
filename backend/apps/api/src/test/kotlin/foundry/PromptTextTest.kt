package foundry

import foundry.application.prompt.ChannelVariable
import foundry.application.prompt.PromptText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.text.Normalizer

/** 본문에서 변수를 찾고 채우는 규칙. */
class PromptTextTest {
    @Test
    fun `variables are listed once in the order they appear`() {
        val text = PromptText("{{주제}} {{ 채널_말투 }} {{b_2}}\n{{\t주제\t}} { } }} {{채널_장면수}}{{a}}")
        assertEquals(listOf("주제", "b_2", "a"), text.variables)
        assertEquals(listOf("채널_말투", "채널_장면수"), text.channelVariables)
        assertEquals(emptyList<String>(), text.problems())
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "{{", "{{}}", "{{ }}", "{{이름}", "{{이 름}}", "{{이름\n}}", "{{a-b}}", "{{{이름}}}", "{{a{{b}}", "{{ㄱ}}",
            "{{가나다라마바사아자차카타파하가나다라마바사아자차카타파하가나다}}",
        ],
    )
    fun `braces that are not a variable are refused`(body: String) =
        assertEquals(1, PromptText("앞 $body 뒤").problems().size)

    /** 화면에는 같은 글자로 보이지만 요청의 이름과 맞지 않는다. */
    @Test
    fun `decomposed hangul is not a name`() =
        assertEquals(1, PromptText(Normalizer.normalize("{{주제}}", Normalizer.Form.NFD)).problems().size)

    @Test
    fun `every reason a body cannot be saved is given at once`() {
        val known = ChannelVariable.entries.joinToString("") { "{{${it.key}}}" }
        assertEquals(emptyList<String>(), PromptText(known + (1..15).joinToString("") { "{{v$it}}" }).problems())
        assertEquals(1, PromptText(known + (1..16).joinToString("") { "{{v$it}}" }).problems().size)
        assertEquals(1, PromptText("{{채널_이름}}").problems().size)
        assertEquals(3, PromptText("{{채널_이름}} {{ " + (1..20).joinToString("") { "{{v$it}}" }).problems().size)
    }

    @Test
    fun `values are put in once and as they are`() {
        val values = mapOf("a" to "{{b}} \$1 \${a} \\n", "b" to "{{a}}")
        assertEquals("[{{b}} \$1 \${a} \\n][{{a}}][{{a}}]", PromptText("[{{a}}][{{ b }}][{{b}}]").fill(values))
        assertEquals("변수 없음 }}", PromptText("변수 없음 }}").fill(emptyMap()))
    }
}
