package foundry.global.web

import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpHeaders
import tools.jackson.core.JacksonException
import tools.jackson.core.JsonPointer
import tools.jackson.core.StreamReadConstraints
import tools.jackson.core.json.JsonFactory
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.InputStream
import java.time.Instant
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit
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
 * null 은 [nullable] 일 때만 받는다. [nullText] 가 없으면 보내지 않은 것과 같게 보고, 있으면 그 글자로 적는다.
 * [nullText] 는 [parseTextFields] 만 본다.
 */
sealed class BodyField(
    val name: String,
    private val required: Boolean,
    private val nullable: Boolean = false,
    val nullText: String? = null,
) {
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

class BooleanField(name: String, required: Boolean = true) : BodyField(name, required) {
    override fun valueProblem(value: JsonNode): String? = if (value.isBoolean) null else "true 나 false 여야 합니다"

    override fun text(value: JsonNode) = value.booleanValue().toString()
}

/**
 * 문자열 필드. `contracts/openapi.yaml` 의 길이와 pattern 을 그대로 옮긴다. 필수가 아니면 null 도 받는다. 필수여도 [nullable] 이면 null 은 받는다.
 * null 이 보내지 않은 것과 다르면 [nullText] 에 받을 수 없는 값을 넣어 구별한다.
 */
class TextField(
    name: String,
    private val length: IntRange,
    private val pattern: Regex? = null,
    required: Boolean = true,
    nullable: Boolean = !required,
    nullText: String? = null,
) : BodyField(name, required, nullable, nullText) {
    override fun valueProblem(value: JsonNode): String? =
        if (value.isString) problem(value.stringValue()) else "문자열이어야 합니다"

    override fun text(value: JsonNode): String = value.stringValue()

    fun problem(text: String): String? = when {
        text.codePointCount(0, text.length) !in length -> "${length.first}~${length.last}자여야 합니다"
        pattern?.matches(text) == false -> "형식이 올바르지 않습니다"
        else -> null
    }
}

/** 값마다 이유를 달리 답하는 문자열 필드. [check] 는 틀린 이유를 답하고, 맞으면 null 이다. */
class CheckedTextField(name: String, private val check: (String) -> String?) : BodyField(name, required = true) {
    override fun valueProblem(value: JsonNode): String? =
        if (value.isString) check(value.stringValue()) else "문자열이어야 합니다"

    override fun text(value: JsonNode): String = value.stringValue()
}

private const val MAX_BODY_BYTES = 64 * 1024

/** 모르는 필드를 이만큼만 알려 준다. 오류 응답이 요청만큼 커지지 않게 한다. */
private const val MAX_UNKNOWN_FIELDS = 10
private const val UNKNOWN_FIELD = "모르는 필드입니다"
private val IDEMPOTENCY_KEY = Regex("[!-~]{8,128}")
private val ETAG = Regex("\"(0|[1-9][0-9]{0,8})\"")
private val TIME_CURSOR = Regex("([0-9]{1,18})_([0-9a-f-]{36})")
internal val UUID_TEXT = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")

/** `contracts/openapi.yaml` 의 `UtcInstant`. `Instant.parse` 는 `+09:00` 도 받으므로 모양을 먼저 본다. */
internal val UTC_INSTANT =
    Regex("""[0-9]{4}-(0[1-9]|1[0-2])-(0[1-9]|[12][0-9]|3[01])T([01][0-9]|2[0-3]):[0-5][0-9]:[0-5][0-9](\.[0-9]{1,9})?Z""")

/** 본문 하나에 담을 수 있는 값, 키, 괄호의 수. 받는 본문은 모두 이보다 훨씬 적다. */
private const val MAX_TOKENS = 10_000L

/** 키 이름은 UTF-8 로 1,000바이트까지. 받는 필드 이름은 모두 이보다 짧다. */
private const val MAX_NAME_BYTES = 1000

/** 중복 키는 뒤의 값으로 조용히 덮이지 않게 거절한다. */
private val strictJson = JsonMapper
    .builder(
        JsonFactory.builder()
            .streamReadConstraints(
                StreamReadConstraints.builder().maxTokenCount(MAX_TOKENS).maxNameLength(MAX_NAME_BYTES).build(),
            ).build(),
    )
    .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
    .build()

fun HttpServletRequest.readTextFields(vararg fields: BodyField): Map<String, String> = parseTextFields(readBody(), *fields)

/**
 * 닫힌 JSON 객체를 통째로 읽는다. 배열이 있거나 null 이 빠진 필드와 다를 때 쓴다.
 * [checks] 는 필드마다 틀린 이유를 답하고, 여기 없는 필드는 거절한다.
 */
fun HttpServletRequest.readJsonObject(checks: Map<String, (JsonNode?) -> String?>): JsonNode =
    readJsonObject { it.problems(checks) }

/** 객체 안의 객체까지 검사할 때 쓴다. [problems] 는 [unknownFields] 를 포함해 틀린 곳을 모두 답한다. */
internal fun HttpServletRequest.readJsonObject(problems: (JsonNode) -> List<ErrorDetail>): JsonNode =
    parseJsonObject(readBody(), problems)

internal fun parseJsonObject(body: ByteArray, problems: (JsonNode) -> List<ErrorDetail>): JsonNode {
    val root = parseObject(body)
    // 객체가 여럿이면 저마다 한도까지 답하므로 합친 뒤에 다시 자른다
    var unknown = 0
    val found = problems(root).filter { it.reason != UNKNOWN_FIELD || unknown++ < MAX_UNKNOWN_FIELDS }
    if (found.isNotEmpty()) throw InvalidRequestException(found)
    return root
}

/** 본문을 한도까지만 읽는다. 로그인은 인증 없이 열려 있어 크기를 제한하지 않으면 메모리를 채울 수 있다. */
private fun HttpServletRequest.readBody(): ByteArray = readBody(inputStream, MAX_BODY_BYTES)

/** 한도가 다르거나 읽는 시간을 제한해야 할 때 쓴다. */
fun readBody(source: InputStream, maxBytes: Int): ByteArray {
    val body = source.readNBytes(maxBytes + 1)
    if (body.size > maxBytes) invalid("", "본문은 ${maxBytes}바이트까지입니다")
    return body
}

/** 닫힌 JSON 객체를 읽는다. [fields] 에 없는 필드도 거절한다. 값은 [BodyField.text] 다. 보내지 않은 필드와 [BodyField.nullText] 가 없는 null 은 빠진다. */
fun parseTextFields(body: ByteArray, vararg fields: BodyField): Map<String, String> {
    val root = parseObject(body)
    val problems = root.problems(fields.associate { it.name to it::problem })
    if (problems.isNotEmpty()) throw InvalidRequestException(problems)
    return fields.mapNotNull { field ->
        root[field.name]?.let { if (it.isNull) field.nullText else field.text(it) }?.let { field.name to it }
    }.toMap()
}

private fun parseObject(body: ByteArray): JsonNode = try {
    strictJson.readTree(body)
} catch (_: JacksonException) {
    invalid("", "JSON 이 아니거나, 같은 키가 두 번 있거나, 키가 너무 길거나, 값이 너무 많습니다")
}.also { if (!it.isObject) invalid("", "JSON 객체가 필요합니다") }

/** [at] 은 [unknownFields] 와 같다. */
internal fun JsonNode.problems(checks: Map<String, (JsonNode?) -> String?>, at: String = ""): List<ErrorDetail> =
    unknownFields(checks.keys, at) +
        checks.mapNotNull { (name, problem) -> problem(this[name])?.let { ErrorDetail("$at/$name", it) } }

/** [at] 은 이 객체의 JSON Pointer 다. 본문 자체면 비운다. */
internal fun JsonNode.unknownFields(known: Set<String>, at: String = ""): List<ErrorDetail> =
    (propertyNames() - known).take(MAX_UNKNOWN_FIELDS)
        .map { ErrorDetail(at + JsonPointer.empty().appendProperty(it), UNKNOWN_FIELD) }

/** 경로의 ID. `UUID.fromString` 은 `1-1-1-1-1` 이나 대문자도 받으므로 모양을 먼저 본다. */
fun parseUuid(name: String, value: String): UUID =
    if (UUID_TEXT.matches(value)) UUID.fromString(value) else invalid(name, "소문자 UUID 여야 합니다")

/** [UTC_INSTANT] 를 통과한 값. 모양은 맞지만 달력에 없는 날(2월 30일)이 남는다. */
fun parseInstant(path: String, value: String): Instant = try {
    Instant.parse(value)
} catch (_: DateTimeParseException) {
    invalid(path, "없는 날짜입니다")
}

fun HttpServletRequest.idempotencyKey(): String =
    getHeaders("Idempotency-Key").toList().singleOrNull()?.takeIf(IDEMPOTENCY_KEY::matches)
        ?: invalid("Idempotency-Key", "공백 없는 ASCII 8~128자 하나가 필요합니다")

/** 목록의 `limit`. 없으면 20 이다. */
fun parseLimit(value: String?): Int {
    if (value == null) return 20
    return value.toIntOrNull()?.takeIf { it in 1..100 } ?: invalid("limit", "1~100 의 정수여야 합니다")
}

/** 조회가 준 ETag 하나만 받는다. `*` 와 약한 ETag 는 어느 버전을 읽었는지 알려 주지 않는다. */
fun HttpServletRequest.expectedVersion(minimum: Int = 1): Int =
    getHeaders(HttpHeaders.IF_MATCH).toList().singleOrNull()?.let(ETAG::matchEntire)?.groupValues?.get(1)?.toInt()
        ?.takeIf { it >= minimum }
        ?: invalid(HttpHeaders.IF_MATCH, "조회 응답의 ETag 하나가 필요합니다")

/** 최근에 만든 것부터 보여 주는 목록의 커서. DB 시각은 마이크로초까지라 잃는 값이 없다. */
fun timeCursor(createdAt: Instant, id: UUID): String = "${ChronoUnit.MICROS.between(Instant.EPOCH, createdAt)}_$id"

/** [timeCursor] 를 읽어 [position] 으로 만든다. */
fun <T> parseTimeCursor(value: String, position: (Instant, UUID) -> T): T {
    val (micros, id) = TIME_CURSOR.matchEntire(value)?.destructured ?: invalid("cursor", "앞 응답의 nextCursor 여야 합니다")
    return position(Instant.EPOCH.plus(micros.toLong(), ChronoUnit.MICROS), parseUuid("cursor", id))
}
