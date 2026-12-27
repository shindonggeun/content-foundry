package foundry.api

import jakarta.servlet.http.HttpServletRequest
import tools.jackson.core.JacksonException
import tools.jackson.core.JsonPointer
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

/** 형식이 틀린 요청. 400 이고 항목별 이유를 모두 담는다. */
class InvalidRequestException(val details: List<ErrorDetail>) :
    RuntimeException("형식이 틀린 요청입니다: ${details.map { it.path }}")

/** 형식은 맞지만 크기가 [size] 인 파일에 없는 구간. 416 이다. */
class RangeNotSatisfiableException(val size: Long) : RuntimeException("파일에 없는 구간입니다")

fun invalid(path: String, reason: String): Nothing =
    throw InvalidRequestException(listOf(ErrorDetail(path, reason)))

/**
 * JSON 본문의 필드. [required] 가 아니면 빠져도 된다.
 * null 은 [nullable] 일 때만 받고, 보내지 않은 것과 같게 본다.
 */
sealed class BodyField(val name: String, private val required: Boolean, private val nullable: Boolean = false) {
    /** 틀린 이유. 맞으면 null. */
    fun problem(value: JsonNode?): String? = when {
        value == null && !required || value?.isNull == true && nullable -> null
        value == null || value.isNull && required -> "필수입니다"
        else -> valueProblem(value)
    }

    protected abstract fun valueProblem(value: JsonNode): String?

    /** [problem] 이 없는 값을 한 가지 글자로 적는다. 요청 해시가 이 값을 쓴다. */
    abstract fun text(value: JsonNode): String
}

/** 정수 필드. `1.0` 과 `1e3` 은 받지 않는다. */
class IntegerField(name: String, private val range: LongRange, required: Boolean = true) : BodyField(name, required) {
    override fun valueProblem(value: JsonNode): String? = when {
        !value.isIntegralNumber -> "정수여야 합니다"
        !value.canConvertToLong() || value.longValue() !in range -> "${range.first}~${range.last} 이어야 합니다"
        else -> null
    }

    override fun text(value: JsonNode) = value.longValue().toString()
}

/** 문자열 필드. `contracts/openapi.yaml` 의 길이와 pattern 을 그대로 옮긴다. 필수가 아니면 null 도 받는다. 필수여도 [nullable] 이면 null 은 받는다. */
class TextField(
    name: String,
    private val length: IntRange,
    private val pattern: Regex? = null,
    required: Boolean = true,
    nullable: Boolean = !required,
) : BodyField(name, required, nullable) {
    override fun valueProblem(value: JsonNode): String? =
        if (value.isString) problem(value.stringValue()) else "문자열이어야 합니다"

    override fun text(value: JsonNode): String = value.stringValue()

    fun problem(text: String): String? = when {
        text.codePointCount(0, text.length) !in length -> "${length.first}~${length.last}자여야 합니다"
        pattern?.matches(text) == false -> "형식이 올바르지 않습니다"
        else -> null
    }
}

private const val MAX_BODY_BYTES = 64 * 1024

/** 모르는 필드를 이만큼만 알려 준다. 오류 응답이 요청만큼 커지지 않게 한다. */
private const val MAX_UNKNOWN_FIELDS = 10
private val IDEMPOTENCY_KEY = Regex("[!-~]{8,128}")
internal val UUID_TEXT = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")

/** 중복 키는 뒤의 값으로 조용히 덮이지 않게 거절한다. */
private val strictJson = JsonMapper.builder()
    .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
    .build()

fun HttpServletRequest.readTextFields(vararg fields: BodyField): Map<String, String> = parseTextFields(readBody(), *fields)

/**
 * 닫힌 JSON 객체를 통째로 읽는다. 배열이 있거나 null 이 빠진 필드와 다를 때 쓴다.
 * [checks] 는 필드마다 틀린 이유를 답하고, 여기 없는 필드는 거절한다.
 */
fun HttpServletRequest.readJsonObject(checks: Map<String, (JsonNode?) -> String?>): JsonNode {
    val root = parseObject(readBody())
    val problems = root.problems(checks)
    if (problems.isNotEmpty()) throw InvalidRequestException(problems)
    return root
}

/** 본문을 한도까지만 읽는다. 로그인은 인증 없이 열려 있어 크기를 제한하지 않으면 메모리를 채울 수 있다. */
private fun HttpServletRequest.readBody(): ByteArray {
    val body = inputStream.readNBytes(MAX_BODY_BYTES + 1)
    if (body.size > MAX_BODY_BYTES) invalid("", "본문은 ${MAX_BODY_BYTES}바이트까지입니다")
    return body
}

/** 닫힌 JSON 객체를 읽는다. [fields] 에 없는 필드도 거절한다. 값은 [BodyField.text] 이고, 보내지 않았거나 null 인 필드는 빠진다. */
fun parseTextFields(body: ByteArray, vararg fields: BodyField): Map<String, String> {
    val root = parseObject(body)
    val problems = root.problems(fields.associate { it.name to it::problem })
    if (problems.isNotEmpty()) throw InvalidRequestException(problems)
    return fields.mapNotNull { field ->
        root[field.name]?.takeUnless { it.isNull }?.let { field.name to field.text(it) }
    }.toMap()
}

private fun parseObject(body: ByteArray): JsonNode = try {
    strictJson.readTree(body)
} catch (_: JacksonException) {
    invalid("", "JSON 이 아니거나 같은 키가 두 번 있습니다")
}.also { if (!it.isObject) invalid("", "JSON 객체가 필요합니다") }

private fun JsonNode.problems(checks: Map<String, (JsonNode?) -> String?>): List<ErrorDetail> =
    (propertyNames() - checks.keys).take(MAX_UNKNOWN_FIELDS)
        .map { ErrorDetail(JsonPointer.empty().appendProperty(it).toString(), "모르는 필드입니다") } +
        checks.mapNotNull { (name, problem) -> problem(this[name])?.let { ErrorDetail("/$name", it) } }

/** 경로의 ID. `UUID.fromString` 은 `1-1-1-1-1` 이나 대문자도 받으므로 모양을 먼저 본다. */
fun parseUuid(name: String, value: String): UUID =
    if (UUID_TEXT.matches(value)) UUID.fromString(value) else invalid(name, "소문자 UUID 여야 합니다")

fun HttpServletRequest.idempotencyKey(): String =
    getHeaders("Idempotency-Key").toList().singleOrNull()?.takeIf(IDEMPOTENCY_KEY::matches)
        ?: invalid("Idempotency-Key", "공백 없는 ASCII 8~128자 하나가 필요합니다")

/** 목록의 `limit`. 없으면 20 이다. */
fun parseLimit(value: String?): Int {
    if (value == null) return 20
    return value.toIntOrNull()?.takeIf { it in 1..100 } ?: invalid("limit", "1~100 의 정수여야 합니다")
}
