package foundry.spike.chatgptplan

import com.networknt.schema.SchemaRegistry
import com.networknt.schema.SpecificationVersion
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.text.Normalizer
import java.time.Duration
import java.util.Base64
import javax.imageio.ImageIO

enum class Verdict(val label: String) { SUCCESS("성공"), FAILURE("실패"), UNKNOWN("미확인") }

class Judgement(val verdict: Verdict, val reason: String)

private const val KOREAN_LONG_MIN = 3_000
private const val SCRIPT_TASK = "바다 밑 케이블을 고치는 방법을 소개하는 30초 영상의 짧은 한국어 대본을 장면 3개로 써 주세요."

/** 스키마 출력 요청과 앱의 검증에 같은 스키마를 쓴다. */
private val SCRIPT_SCHEMA = json.readTree(
    """
    {
      "type": "object",
      "additionalProperties": false,
      "required": ["title", "scenes"],
      "properties": {
        "title": {"type": "string"},
        "scenes": {
          "type": "array",
          "items": {
            "type": "object",
            "additionalProperties": false,
            "required": ["order", "narration", "seconds"],
            "properties": {
              "order": {"type": "integer"},
              "narration": {"type": "string"},
              "seconds": {"type": "number"}
            }
          }
        }
      }
    }
    """,
)

/** 앱이 실행하는 검색 함수를 흉내 낸다. 실제 검색은 하지 않고, 모델이 미리 알 수 없는 값을 결과로 돌려준다. */
private object FakeSearch {
    const val MARKER = "NR-7304"
    private const val NAME = "searxng_search"
    private val PARAMETERS = json.readTree(
        """{"type":"object","additionalProperties":false,"required":["query"],"properties":{"query":{"type":"string"}}}""",
    )

    /** 이 연결에서는 함수를 namespace 로 묶어 보내야 한다. */
    val TOOL: JsonNode = json.createObjectNode()
        .put("type", "namespace").put("name", "research").put("description", "조사에 쓰는 검색 도구").apply {
            putArray("tools").addObject().put("type", "function").put("name", NAME)
                .put("description", "웹을 검색해 제목과 내용을 돌려준다").put("strict", true).set("parameters", PARAMETERS)
        }

    /** 함수 호출에 답하는 입력 항목. 이름이나 인자가 선언과 다르면 null. */
    fun answer(call: JsonNode): ObjectNode? {
        val callId = call.text("call_id") ?: return null
        val arguments = call.text("arguments")?.let { parseJson(it.toByteArray()) } ?: return null
        if (call.text("name") != NAME || violations(PARAMETERS, arguments) > 0) return null
        return json.createObjectNode().put("type", "function_call_output").put("call_id", callId)
            .put("output", """{"results":[{"title":"시험용 케이블 안내","content":"시험용 케이블의 관리 번호는 $MARKER 이다."}]}""")
    }
}

/** 화면 검수용 이미지 입력을 흉내 낸 색 띠. 글꼴에 따라 달라지지 않게 글자를 넣지 않는다. */
private object ColorBands {
    val NAMES = listOf("yellow", "blue", "red", "green")
    private val COLORS = listOf(Color.YELLOW, Color.BLUE, Color.RED, Color(0, 128, 0))

    fun dataUrl(): String {
        val image = BufferedImage(320, 180, BufferedImage.TYPE_INT_RGB)
        for (x in 0 until image.width) for (y in 0 until image.height) image.setRGB(x, y, COLORS[x / 80].rgb)
        val png = ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
        return "data:image/png;base64,${Base64.getEncoder().encodeToString(png)}"
    }
}

private fun violations(schema: JsonNode, value: JsonNode): Int =
    SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12).getSchema(schema).validate(value).size

enum class Probe(val id: String, private val prompt: String) {
    STREAM("stream", "해저 케이블이 무엇인지 한국어 두 문장으로 설명해 주세요."),
    JSON_SCHEMA("json-schema", SCRIPT_TASK),
    JSON_TEXT("json-text", "$SCRIPT_TASK 설명이나 코드 블록 없이 다음 JSON Schema 에 맞는 JSON 만 출력하세요.\n$SCRIPT_SCHEMA"),
    FUNCTION_CALL("function-call", "시험용 케이블의 관리 번호를 검색 도구로 찾아서 그 번호를 한국어 한 문장으로 알려 주세요."),
    WEB_SEARCH("web-search", "웹을 검색해서 오늘 확인할 수 있는 해저 케이블 관련 소식 하나를 한국어 두 문장으로 알려 주세요."),
    IMAGE("image", "이미지의 세로 띠 색을 왼쪽부터 차례대로 영어 소문자 단어로, 쉼표로 구분해 한 줄로만 쓰세요."),
    KOREAN_LONG(
        "korean-long",
        "해저 케이블의 역사, 설치, 고장, 수리를 다루는 한국어 해설 대본을 써 주세요. " +
            "공백을 뺀 한글만 4,000자 이상이 되게 하고, 중간에 줄이거나 나누지 말고 끝까지 한 번에 쓰세요.",
    ),
    ;

    fun request(model: String): ObjectNode {
        val body = json.createObjectNode()
            .put("model", model).put("store", false).put("stream", true)
            .put("instructions", "한국어 영상 대본을 쓰는 작가로서 요청한 내용만 출력하세요.")
        val content = body.putArray("input").addObject().put("role", "user").putArray("content")
        content.addObject().put("type", "input_text").put("text", prompt)
        if (this == IMAGE) content.addObject().put("type", "input_image").put("image_url", ColorBands.dataUrl())
        if (this == JSON_SCHEMA) {
            body.putObject("text").putObject("format")
                .put("type", "json_schema").put("name", "script").put("strict", true).set("schema", SCRIPT_SCHEMA)
        }
        if (this == FUNCTION_CALL) body.putArray("tools").add(FakeSearch.TOOL)
        if (this == WEB_SEARCH) body.putArray("tools").addObject().put("type", "web_search")
        return body
    }

    fun judge(answer: Answer): Judgement {
        val code = answer.error?.toString()
        return when (answer.ending) {
            Ending.COMPLETED -> judgeCompleted(answer)
            Ending.LOST -> unknown("응답 유실(${answer.reason})")
            Ending.CUT_OFF -> unknown("완료 이벤트 없이 끝남")
            Ending.INCOMPLETE -> failure("불완전 종료(${answer.reason ?: "이유 없음"})")
            Ending.FAILED -> if (isInconclusive(answer)) unknown("응답 오류 $code") else failure("응답 오류 $code")
            Ending.REJECTED -> "HTTP ${answer.status} $code".let { if (isInconclusive(answer)) unknown(it) else failure(it) }
        }
    }

    private fun judgeCompleted(answer: Answer): Judgement {
        val text = answer.text
        if (answer.refused) return failure("모델이 답변을 거절함")
        if (text.isBlank() && this != FUNCTION_CALL) return failure("완료됐지만 글이 없음")
        return when (this) {
            STREAM -> success("스트림 완료")
            JSON_SCHEMA -> judgeScript(text)
            JSON_TEXT -> judgeScript(text.withoutCodeFence())
            WEB_SEARCH -> if (answer.searchedWeb) success("web_search_call 확인") else unknown("완료됐지만 검색 호출이 보이지 않음")
            FUNCTION_CALL ->
                if (FakeSearch.MARKER in text) success("함수 호출과 결과 전달 확인") else unknown("완료됐지만 함수 결과가 답에 없음")
            IMAGE -> judgeColors(text)
            KOREAN_LONG -> judgeKorean(text)
        }
    }

    private fun judgeScript(text: String): Judgement {
        val script = parseJson(text.toByteArray()) ?: return failure("JSON 으로 읽을 수 없음")
        val errors = violations(SCRIPT_SCHEMA, script)
        if (errors > 0) return failure("스키마 불일치 ${errors}건")
        val scenes = script.get("scenes").size()
        return if (scenes > 0) success("앱 스키마 검증 통과, 장면 ${scenes}개") else failure("장면이 없음")
    }

    private fun judgeColors(text: String): Judgement {
        val seen = Regex("[a-z]+").findAll(text.lowercase()).map { it.value }.filter { it in ColorBands.NAMES }.toList()
        return when {
            seen == ColorBands.NAMES -> success("색 4개의 순서를 맞게 읽음")
            seen.isEmpty() -> unknown("완료됐지만 답에 영어 색 이름이 없음")
            else -> failure("이미지를 받았지만 색을 잘못 읽음")
        }
    }

    private fun judgeKorean(text: String): Judgement {
        if ('\uFFFD' in text) return failure("깨진 글자(U+FFFD) 있음")
        if (!Normalizer.isNormalized(text, Normalizer.Form.NFC)) return failure("NFC 가 아님")
        val hangul = text.count { it in '가'..'힣' }
        // 짧게 쓴 것은 긴 출력을 못 받는다는 뜻이 아니다
        return if (hangul >= KOREAN_LONG_MIN) success("한글 ${hangul}자, NFC") else unknown("한글 ${hangul}자로 기준 ${KOREAN_LONG_MIN}자 미달")
    }

    /** 기능이 되는지와 상관없는 오류. 인증, 한도, 자격, 서버 장애가 여기에 든다. */
    private fun isInconclusive(answer: Answer) = blocksRest(answer) || answer.status == 429 || (answer.status ?: 0) >= 500 ||
        answer.error?.code in setOf("server_error", "rate_limit_exceeded")

    companion object {
        /** 이 오류가 나오면 남은 항목도 같은 이유로 실패하므로 호출하지 않는다. */
        fun blocksRest(answer: Answer): Boolean {
            val code = answer.error?.code.orEmpty()
            return answer.status == 401 || code == "subscription_sharing_usage_limit_exceeded" || code.endsWith("user_not_eligible")
        }

        private fun success(reason: String) = Judgement(Verdict.SUCCESS, reason)
        private fun failure(reason: String) = Judgement(Verdict.FAILURE, reason)
        private fun unknown(reason: String) = Judgement(Verdict.UNKNOWN, reason)
    }
}

private fun String.withoutCodeFence(): String =
    Regex("```(?:json)?\\s*\\n(.*)\\n```", RegexOption.DOT_MATCHES_ALL).matchEntire(trim())?.groupValues?.get(1) ?: this

/** 항목마다 한 번씩만 호출하고 결과를 표로 낸다. */
class ProbeRunner(private val session: Session, private val api: PlanApi, private val out: PrintStream) {
    private class Row(val probe: Probe, val judgement: Judgement, val elapsed: Duration? = null, val length: Int? = null)

    fun run(probes: List<Probe>, requestedModel: String?, showText: Boolean) {
        val models = api.models(session.accessToken()).map { it.slug }
        val model = if (requestedModel == null) models.firstOrNull() else models.find { it == requestedModel }
        model ?: throw SpikeException(if (models.isEmpty()) "쓸 수 있는 모델이 없습니다." else "모델 목록에 없는 slug 입니다. models 로 확인하세요.")

        var stopped: String? = null
        val rows = probes.map { probe ->
            stopped?.let { return@map Row(probe, Judgement(Verdict.UNKNOWN, "호출하지 않음: $it")) }
            val accessToken = try {
                session.accessToken()
            } catch (e: SpikeException) {
                out.println(e.message)
                stopped = "토큰 갱신 실패"
                return@map Row(probe, Judgement(Verdict.UNKNOWN, "호출하지 않음: $stopped"))
            }
            out.println("${probe.id}: 호출 중")
            val startedAt = System.nanoTime()
            val (answer, judgement) = call(probe, accessToken, model)
            val elapsed = Duration.ofNanos(System.nanoTime() - startedAt)
            if (Probe.blocksRest(answer)) stopped = "앞 항목의 ${answer.error?.code ?: "HTTP ${answer.status}"}"
            if (showText && answer.text.isNotEmpty()) out.println(answer.text.printable())
            out.println("${probe.id}: ${judgement.verdict.label}")
            if (probe == Probe.STREAM && judgement.verdict != Verdict.SUCCESS && stopped == null) stopped = "stream 이 성공하지 않음"
            Row(probe, judgement, elapsed, answer.text.codePointCount(0, answer.text.length))
        }
        out.println()
        out.println("| 항목 | 결과 | 모델 | 시간 | 글자 수 | 판정 이유 |")
        out.println("| --- | --- | --- | --- | --- | --- |")
        rows.forEach { row ->
            val seconds = row.elapsed?.let { "%d.%d초".format(it.toSeconds(), it.toMillisPart() / 100) } ?: "-"
            val usedModel = if (row.elapsed == null) "-" else "`$model`"
            out.println("| ${row.probe.id} | ${row.judgement.verdict.label} | $usedModel | $seconds | ${row.length ?: "-"} | ${row.judgement.reason} |")
        }
    }

    /** 함수 호출 시험만 두 번 보낸다. 첫 응답의 함수 호출에 앱이 답하고, 그 결과로 글을 받는다. */
    private fun call(probe: Probe, accessToken: String, model: String): Pair<Answer, Judgement> {
        val request = probe.request(model)
        val answer = api.respond(accessToken, request)
        if (probe != Probe.FUNCTION_CALL || answer.ending != Ending.COMPLETED) return answer to probe.judge(answer)

        val calls = answer.output.filter { it.text("type") == "function_call" }
        if (calls.isEmpty()) return answer to Judgement(Verdict.UNKNOWN, "완료됐지만 함수 호출이 없음")
        val results = calls.map { FakeSearch.answer(it) ?: return answer to Judgement(Verdict.FAILURE, "함수 이름이나 인자가 선언과 다름") }
        // 서버에 대화가 남지 않으므로 추론 항목까지 그대로 다시 보낸다
        (request.get("input") as ArrayNode).addAll(answer.output).addAll(results)
        val final = api.respond(accessToken, request)
        val judgement = probe.judge(final)
        if (judgement.verdict == Verdict.SUCCESS) return final to judgement
        // 암호화된 내용이 없는 추론 항목은 서버가 찾지 못해 거절할 수 있다. 함수 도구가 안 된다는 뜻이 아니다
        val incomplete = answer.output.any { it.text("type") == "reasoning" && it.text("encrypted_content") == null }
        val verdict = if (incomplete) Verdict.UNKNOWN else judgement.verdict
        return final to Judgement(verdict, "함수 결과 전달: ${judgement.reason}" + if (incomplete) ", 추론 항목에 암호화된 내용이 없음" else "")
    }
}
