package foundry.domainlayer.content.application.service

import foundry.domainlayer.content.domain.model.RevisionDraft
import foundry.domainlayer.content.domain.model.SceneDraft
import foundry.support.Contracts
import foundry.support.sampleDraft
import foundry.support.toBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

/** P2-15: 콘텐츠 편집의 본문과 답변 속의 초안을 읽는 규칙. 편집 API 의 응답은 [ContentEditPostgresTest] 가 본다. */
class DraftJsonTest {
    private val scene = """"durationMs":5000,"narration":"말","caption":"자막""""

    @Test
    fun `draft is read as it is written`() {
        val drafts = Contracts.read("fixtures/script-draft.valid.json").values().map { readRevisionDraft(it).value }
        assertEquals(sampleDraft, drafts[0])
        assertEquals(listOf(null, null), drafts[1]!!.scenes[0].let { listOf(it.imagePrompt, it.videoPrompt) })
        // 앞뒤 공백도 다듬지 않는다
        val spaced = read("""{"title":" 제목 ","scenes":[{"durationMs":1,"narration":"말\n","caption":" 자막"}]}""").value
        assertEquals(RevisionDraft(" 제목 ", listOf(SceneDraft(1, "말\n", " 자막"))), spaced)
    }

    /** 스키마 파일, 편집 API 의 계약, 읽는 코드가 같은 곳을 거절한다. */
    @TestFactory
    fun `schema, edit body and code agree`(): List<DynamicTest> {
        val file = Contracts.read("script-draft.schema.json")
        val schemas = listOf(Contracts.schema(file), Contracts.openApiSchema("ContentEdit"))
        val sceneSchemas = listOf(
            Contracts.schema(
                Contracts.json.createObjectNode().put("\$ref", "#/\$defs/scene").set("\$defs", file["\$defs"]),
            ),
            Contracts.openApiSchema("SceneEdit"),
        )
        val valid = Contracts.read("fixtures/script-draft.valid.json").values().mapIndexed { index, it -> "valid $index" to it }
        val invalid = Contracts.read("fixtures/script-draft.invalid.json").values().map { it["name"].asString() to it["instance"] }
        return (valid + invalid + edges()).map { (name, draft) ->
            dynamicTest(name) {
                val problems = readRevisionDraft(draft).problems.keys
                schemas.forEach { assertEquals(Contracts.violations(it, draft), problems) }
                draft["scenes"].values().filter { it.isObject }.forEach { scene ->
                    val found = readSceneDraft(scene).problems.keys
                    sceneSchemas.forEach { assertEquals(Contracts.violations(it, scene), found) }
                }
            }
        }
    }

    /** 모르는 필드, 빠지거나 종류가 틀린 필드의 순서이고, 장면은 적힌 순서다. */
    @Test
    fun `wrong shapes are listed in order with their reasons`() {
        assertProblems(
            """{"b":1,"scenes":["a",{"durationMs":"1","imagePrompt":1,"a/b":1,"caption":null}]}""",
            "/b" to "모르는 필드입니다",
            "/title" to "필수입니다",
            "/scenes/0" to "객체여야 합니다",
            "/scenes/1/a~1b" to "모르는 필드입니다",
            "/scenes/1/durationMs" to "정수여야 합니다",
            "/scenes/1/narration" to "필수입니다",
            "/scenes/1/caption" to "필수입니다",
            "/scenes/1/imagePrompt" to "문자열이어야 합니다",
        )
        assertProblems("""{"title":1,"scenes":{}}""", "/title" to "문자열이어야 합니다", "/scenes" to "배열이어야 합니다")
        // 장면 수가 틀리면 장면마다의 이유를 적지 않는다
        val many = List(61) { "{}" }.joinToString(",")
        assertProblems("""{"title":"제목","scenes":[$many]}""", "/scenes" to "장면은 1~60개여야 합니다")
    }

    /** 스키마의 `integer` 는 5000.0 도 받지만 저장할 정수와 다른 글자다. */
    @Test
    fun `length is a plain integer in milliseconds`() {
        listOf("5000.0", "5e3", "true").forEach {
            assertProblems(draftWith(""""durationMs":$it"""), "/scenes/0/durationMs" to "정수여야 합니다")
        }
        listOf("0", "60001", "4294967297").forEach {
            assertProblems(draftWith(""""durationMs":$it"""), "/scenes/0/durationMs" to "1~60000ms 여야 합니다")
        }
    }

    /** 모양이 맞아야 글자를 본다. 고쳐서 받지 않는다. */
    @Test
    fun `text that cannot be stored is refused where it is`() {
        val wrong = "공백만 있거나 쓸 수 없는 문자가 있습니다"
        listOf("탭\\t", "숨김\\uDB40\\uDC41", "방향\\u202E", "줄\\r\\n").forEach {
            assertProblems(draftWith(""""durationMs":1""", caption = it), "/scenes/0/caption" to wrong)
        }
        assertProblems(
            draftWith(""""durationMs":1""", caption = "\\u1100\\u1161"),
            "/scenes/0/caption" to "NFC 로 정규화한 글자여야 합니다",
        )
        assertProblems("""{"title":"두\n줄","scenes":[{$scene}],"x":1}""", "/x" to "모르는 필드입니다")
    }

    @Test
    fun `unknown fields are listed up to ten in the whole draft`() {
        val unknown = (1..6).joinToString(",") { "\"x$it\":1" }
        val problems = read("""{"title":"제목",$unknown,"scenes":[{$scene,$unknown},{$scene,$unknown}]}""").problems
        assertEquals((1..6).map { "/x$it" } + (1..4).map { "/scenes/0/x$it" }, problems.keys.toList())
    }

    /** 이름 대신 그 필드가 든 객체의 위치만 답한다. 초안 자체면 빈 문자열이고, 이름이 빈 필드는 `/` 라 겹치지 않는다. */
    @Test
    fun `names that are long or hidden are not repeated`() {
        val hidden = "이름이 길거나 쓸 수 없는 문자가 든 모르는 필드가 있습니다"
        val names = listOf("가".repeat(101), "나".repeat(101)).joinToString(",") { "\"$it\":1" }
        assertProblems(
            """{"title":"제목",$names,"":1,"scenes":[{$scene},{$scene,$names,"${"😀".repeat(100)}":1}]}""",
            "" to hidden,
            "/" to "모르는 필드입니다",
            "/scenes/1" to hidden,
            "/scenes/1/${"😀".repeat(100)}" to "모르는 필드입니다",
        )
        // 줄바꿈, 태그 문자, 방향 제어 문자, 짝 없는 surrogate 둘
        listOf("a\nb", "a\uDB40\uDC41", "a\u202Eb", "\uD800a", "a\uDC00").forEach {
            assertEquals(mapOf("" to hidden), readSceneDraft((json("{$scene}") as ObjectNode).put(it, 1)).problems)
        }
    }

    @Test
    fun `one scene is read on its own`() {
        val whole = readSceneDraft(json("""{$scene,"imagePrompt":null,"videoPrompt":"바다"}"""))
        assertEquals(SceneDraft(5000, "말", "자막", imagePrompt = null, videoPrompt = "바다"), whole.value)
        val shape = readSceneDraft(json("""{"durationMs":5000,"caption":"자막","seq":1}"""))
        assertNull(shape.value)
        assertEquals(listOf("/seq", "/narration"), shape.problems.keys.toList())
        assertEquals(setOf("/caption"), readSceneDraft(json("""{"durationMs":1,"narration":"말","caption":" "}""")).problems.keys)
        // 초안 전체를 장면 하나로 읽지 않는다
        val draft = readSceneDraft(json("""{"title":"제목","scenes":[{$scene}]}""")).problems.keys
        assertEquals(setOf("/title", "/scenes", "/durationMs", "/narration", "/caption"), draft)
    }

    /** 글자 필드마다 한도와 그다음 길이, 빈 값, 공백, 다른 종류. 장면은 한도와 그다음 수. fixture 로 적기에는 길다. */
    private fun edges(): List<Pair<String, JsonNode>> {
        val limits = mapOf(
            "/title" to 100, "/scenes/0/narration" to 1000, "/scenes/0/caption" to 500,
            "/scenes/0/imagePrompt" to 2000, "/scenes/0/videoPrompt" to 2000,
        )
        val texts = limits.flatMap { (path, limit) ->
            val values = mapOf(
                "$limit" to "😀".repeat(limit), "${limit + 1}" to "😀".repeat(limit + 1), "empty" to "", "blank" to " ", "number" to 1,
            )
            values.map { (name, value) ->
                val draft = json(sampleDraft.toBody())
                val parent = draft.at(path.substringBeforeLast("/")) as ObjectNode
                parent.set(path.substringAfterLast("/"), Contracts.json.valueToTree<JsonNode>(value))
                "$path $name" to draft
            }
        }
        val counts = listOf(60, 61).map { "$it scenes" to json(RevisionDraft("제목", List(it) { sampleDraft.scenes[0] }).toBody()) }
        return texts + counts
    }

    private fun draftWith(duration: String, caption: String = "자막") =
        """{"title":"제목","scenes":[{$duration,"narration":"말","caption":"$caption"}]}"""

    private fun json(text: String): JsonNode = Contracts.json.readTree(text)

    private fun read(text: String) = readRevisionDraft(json(text))

    private fun assertProblems(text: String, vararg problems: Pair<String, String>) {
        val reading = read(text)
        assertNull(reading.value)
        assertEquals(problems.toList(), reading.problems.toList())
    }
}
