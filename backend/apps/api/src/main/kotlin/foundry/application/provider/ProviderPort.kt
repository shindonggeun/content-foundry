package foundry.application.provider

import foundry.application.sha256Hex
import foundry.application.stableHash
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * 외부 공급사 호출. DB 트랜잭션 밖에서 부른다.
 *
 * 요청 키 하나에 [submit] 은 한 번만 부른다. [ProviderRejectedException] 만 접수되지 않은 것이 확실하고,
 * 여기에 적지 않은 예외도 모두 결과 불명으로 본다. 다시 제출하지 않고 [find] 로 확인한다.
 */
interface ProviderPort {
    fun capabilities(): Set<Capability>

    /** 예산 예약에 쓸 값과 실제로 부를 곳을 적는다. 외부 호출과 부작용이 없다. */
    fun prepare(request: ProviderRequest): PreparedRequest

    /**
     * @throws ProviderRejectedException 접수되지 않았다. 다시 하려면 새 요청 키를 쓴다
     * @throws ProviderResponseLostException 접수됐는지 알 수 없다
     */
    fun submit(prepared: PreparedRequest): Submission

    /**
     * @throws ProviderUnavailableException 조회만 실패했다. 다시 불러도 된다
     * @throws UnknownProviderRequestException 공급사가 모르는 요청이다
     */
    fun poll(ref: ProviderRequestRef): ProviderStatus

    /**
     * 끝난 요청의 결과. 실패한 요청은 결과물이 비어 있고 영수증만 있다. 예외는 [poll] 과 같고,
     * 끝나지 않았으면 IllegalStateException 이다.
     */
    fun collect(ref: ProviderRequestRef): ProviderResult

    /**
     * 요청 키로 접수 기록을 찾는다. null 만으로 제출하지 않았다고 판단하지 않는다.
     * @throws ProviderUnavailableException 조회만 실패했다. 다시 불러도 된다
     */
    fun find(requestKey: String): Submission?
}

enum class Capability { RESEARCH, IMAGE }

/** [inputHash] 는 어댑터와 상관없이 같다. 필드의 종류나 순서를 바꾸면 저장된 해시와 어긋난다. */
sealed interface ProviderInput {
    val capability: Capability
    val inputHash: String
}

/** 결과는 claim pack JSON 바이트다. P2 에서 실제 조사를 붙이기 전에 타입으로 바꾼다. */
data class ResearchInput(val topicId: UUID, val researchRevision: Int, val question: String) : ProviderInput {
    override val capability get() = Capability.RESEARCH
    override val inputHash
        get() = stableHash(capability.name, topicId.toString(), researchRevision.toString(), question)
}

data class ImageInput(val prompt: String, val width: Int, val height: Int) : ProviderInput {
    override val capability get() = Capability.IMAGE
    override val inputHash get() = stableHash(capability.name, prompt, width.toString(), height.toString())
}

/** [requestedAt] 은 입력 해시에 들어가지 않는다. */
data class ProviderRequest(val requestKey: String, val input: ProviderInput, val requestedAt: Instant)

/** [provider], [sourceMode], [model] 은 어댑터가 실제로 부르는 곳이다. 예산을 다른 공급사의 계정에서 잡지 않게 한다. */
data class PreparedRequest(
    val request: ProviderRequest,
    val estimatedMax: BigDecimal,
    val unit: UsageUnit,
    val provider: String,
    val sourceMode: SourceMode,
    val model: String,
) {
    val requestKey: String get() = request.requestKey
    val inputHash: String get() = request.input.inputHash
}

/**
 * 공급사가 접수하며 준 참조. DB 와 로그에 남으므로 비밀이 든 URL 을 쓰지 않는다.
 * 형식이 맞지 않으면 접수한 뒤에 예외가 나고 참조를 잃는다. 어댑터는 공급사의 형식이 여기에 맞는지 먼저 확인한다.
 */
@JvmInline
value class ProviderRequestRef(val value: String) {
    init {
        require(value.length in 1..200 && value.all { it in '!'..'~' }) { "참조는 보이는 ASCII 1~200자입니다" }
    }
}

data class Submission(
    val ref: ProviderRequestRef,
    val requestKey: String,
    val inputHash: String,
    val submittedAt: Instant,
)

enum class ProviderStatus { ACCEPTED, SUCCEEDED, FAILED }

class ProviderResult(val artifacts: List<Artifact>, val receipt: UsageReceipt)

/** 파일 전체를 메모리에 둔다. P3 에서 영상을 다루기 전에 파일이나 스트림으로 바꾼다. */
class Artifact(val mediaType: String, val bytes: ByteArray) {
    val sha256: String = sha256Hex(bytes)
}

/**
 * `contracts/usage-receipt.schema.json` 과 같은 규칙. 금액은 `==` 대신 compareTo 로 비교한다(1.0 과 1 은 같다).
 * @throws InvalidReceiptException 규칙에 맞지 않는 값이다
 */
data class UsageReceipt(
    val requestKey: String,
    val provider: String,
    val capability: Capability,
    val unit: UsageUnit,
    val estimatedMax: BigDecimal,
    /** null 이면 아직 모른다는 뜻이고 0 이 아니다. */
    val actual: BigDecimal?,
    val outcome: UsageOutcome,
    val sourceMode: SourceMode,
    val observedAt: Instant,
    /** null 이면 아직 모른다는 뜻이고 0 이 아니다. */
    val cashAmount: BigDecimal?,
    val currency: String?,
) {
    init {
        val amounts = mapOf("estimatedMax" to estimatedMax, "actual" to actual, "cashAmount" to cashAmount)
        amounts.forEach { (field, amount) -> rule(field, amount == null || amount.signum() >= 0, "음수는 적지 않습니다") }
        rule("actual", (actual == null) == (outcome == UsageOutcome.UNKNOWN), "결과를 모를 때만 사용량을 비웁니다")
        rule(
            if (cashAmount == null) "cashAmount" else "currency", (cashAmount == null) == (currency == null),
            "현금과 통화는 함께 적습니다",
        )
        if (outcome == UsageOutcome.RELEASED) {
            rule("actual", actual?.signum() == 0, "해제한 예약의 사용량은 0 입니다")
            rule("cashAmount", (cashAmount?.signum() ?: 0) == 0, "해제한 예약의 현금은 0 입니다")
        }
        if (sourceMode == SourceMode.MOCK) {
            rule("cashAmount", cashAmount?.signum() == 0, "모의 요청의 현금은 0 입니다")
        } else {
            rule("cashAmount", outcome != UsageOutcome.UNKNOWN || cashAmount == null, "결과를 모르면 현금도 비웁니다")
        }
    }

    private fun rule(field: String, holds: Boolean, reason: String) {
        if (!holds) throw InvalidReceiptException(field, reason)
    }
}

/** 영수증의 값이 계약의 규칙에 맞지 않는다. [field] 는 틀린 항목이다. */
class InvalidReceiptException(val field: String, val reason: String) : IllegalArgumentException("$field: $reason")

enum class UsageUnit { USD, CREDITS, CHARACTERS, IMAGES, SECONDS, QUOTA_UNITS }

enum class UsageOutcome { SETTLED, RELEASED, UNKNOWN }

enum class SourceMode { MOCK, MANUAL_IMPORT, LOCAL, OFFICIAL_API }

class ProviderRejectedException(requestKey: String, val retryAfter: Duration?) :
    RuntimeException("공급사가 요청을 접수하지 않았습니다: $requestKey")

class ProviderResponseLostException(requestKey: String) :
    RuntimeException("공급사 응답을 받지 못했습니다: $requestKey")

class ProviderUnavailableException(cause: Throwable) :
    RuntimeException("공급사 조회에 실패했습니다", cause)

class UnknownProviderRequestException(ref: ProviderRequestRef) :
    RuntimeException("공급사가 모르는 요청입니다: ${ref.value}")
