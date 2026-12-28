package foundry

import foundry.application.conversation.JsonSearch
import foundry.application.conversation.findJsonObject
import foundry.support.Contracts
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.time.Duration

/** P2-13: 붙여 넣은 답변에서 JSON 객체 하나를 찾는 규칙. */
class JsonSearchTest {
    @ParameterizedTest
    @MethodSource("found")
    fun `one object is found`(json: String, text: String) =
        assertEquals(Contracts.json.readTree(json), (find(text) as JsonSearch.Found).json)

    @ParameterizedTest
    @MethodSource("missing")
    fun `anything else is explained without quoting the text`(reason: String, text: String) =
        assertEquals(reason, (find(text) as JsonSearch.Missing).reason)

    /** 여는 괄호마다 다시 읽으면 제곱 시간이 걸린다. */
    @Test
    fun `hostile text ends quickly`() {
        val texts = listOf(
            "{".repeat(100_000),
            "{\n".repeat(50_000),
            "{\"a\":".repeat(20_000),
            "```json\n{}\n```\n".repeat(20_000),
            "`".repeat(100_000),
            "```\n[\n```\n".repeat(10_000),
            "$A " + ",;\n".repeat(33_000) + "{",
            "{\"items\":[" + "{\"k\":\"가나다라마바사\"},".repeat(5_500) + "{}]}",
        )
        val found = assertTimeoutPreemptively<List<Boolean>>(Duration.ofSeconds(2)) { texts.map { find(it) is JsonSearch.Found } }
        assertEquals(listOf(false, false, false, false, false, false, false, true), found)
    }

    private fun find(text: String) = findJsonObject(text)

    private companion object {
        const val A = """{"a":1}"""

        @JvmStatic
        fun found() = listOf(
            arrayOf(A, "다음은 결과입니다.\n\n```json\n$A\n```\n\n도움이 되셨길!"),
            arrayOf(A, "결과:\n$A\n이상입니다. {참고}"),
            arrayOf(A, "$A\n\n예: {\"b\":2} 처럼 씁니다"),
            arrayOf(A, "[참고] 결과는 다음과 같습니다 $A"),
            arrayOf(A, "```bash\nnpm i\n```\n```json\n\n  $A\n\n```"),
            arrayOf(A, "```bash\nnpm i\n```\n결과: $A 끝"),
            arrayOf(A, "값은 ```$A``` 입니다"),
            arrayOf(A, "```json\n$A\n"),
            arrayOf(A, "```json\r\n$A\r\n```\r\n"),
            arrayOf("""{"code":"```"}""", "  ````json\n{\"code\":\"```\"}\n  ````\n"),
            arrayOf("""{"text":"a } b { ``` c","n":[1,null]}""", """{"text":"a } b { ``` c","n":[1,null]} 뒤"""),
            arrayOf("{}", "{}"),
            arrayOf(A, "값은 $A, 이렇게 씁니다"),
            arrayOf(A, "$A; 다음 {예}"),
            arrayOf(A, "```\n[장면 1]\n해가 뜬다\n```\n```json\n$A\n```"),
            arrayOf(A, "$A\n[참고] 끝"),
            arrayOf(A, "```\n[장면 1]\n해가 뜬다\n```\n$A"),
            arrayOf(A, "```markdown\n[1]: http://x\n```\n$A"),
        )

        @JvmStatic
        fun missing() = listOf(
            arrayOf("`{` 로 시작하는 코드 블록이 2개입니다. 하나만 남겨 주세요", "```json\n$A\n```\n또는\n```json\n{\"b\":2}\n```"),
            arrayOf("4번째 줄에서 시작한 코드 블록에 JSON 객체 하나 말고 다른 것이 있습니다", "결과\n\n```json\n$A\n{\"b\":2}\n```"),
            arrayOf("2번째 줄에서 시작한 코드 블록에 JSON 객체 하나 말고 다른 것이 있습니다", "```json\n$A\n// 비밀\n```"),
            arrayOf("JSON 객체가 둘 이상 이어져 있습니다. 하나만 남겨 주세요", "$A\n{\"b\":2}"),
            arrayOf("JSON 객체가 둘 이상 이어져 있습니다. 하나만 남겨 주세요", "$A,\n{\"b\":2}"),
            arrayOf("JSON 객체가 둘 이상 이어져 있습니다. 하나만 남겨 주세요", "$A ;\n\n{\"b\":2}"),
            arrayOf("2번째 줄의 코드 블록은 배열입니다. JSON 객체 하나가 필요합니다", "```json\n[$A,{\"b\":2}]\n```"),
            arrayOf("4번째 줄의 코드 블록은 배열입니다. JSON 객체 하나가 필요합니다", "결과\n```json\n\n[1, $A]\n```"),
            arrayOf("2번째 줄의 코드 블록은 배열입니다. JSON 객체 하나가 필요합니다", "```\n[1, 2]\n```\n예: $A"),
            arrayOf("2번째 줄의 코드 블록은 배열입니다. JSON 객체 하나가 필요합니다", "```json\n[\"x\", $A"),
            arrayOf("2번째 줄의 JSON 은 배열입니다. 객체 하나가 필요합니다", "결과\n[\"x\", $A\n]"),
            arrayOf("3번째 줄의 JSON 은 배열입니다. 객체 하나가 필요합니다", "결과\n[\n  $A]"),
            arrayOf("3번째 줄에서 JSON 을 읽지 못했습니다", "```json\n{\"a\":1,\n \"비밀\":}\n```"),
            arrayOf("4번째 줄에서 JSON 을 읽지 못했습니다", "설명\n\n{\"a\": [1, 2\n\"b\": 3}"),
            arrayOf("1번째 줄에서 JSON 을 읽지 못했습니다", """{"a":1,"x":{"비밀":1,"비밀":2}}"""),
            arrayOf("1번째 줄에서 JSON 을 읽지 못했습니다", "함수는 f(x) = {x | x > 0} 입니다"),
            arrayOf("JSON 객체를 찾지 못했습니다", "그냥 글입니다."),
            arrayOf("JSON 객체를 찾지 못했습니다", "글 끝에서 연 블록\n```json"),
        )
    }
}
