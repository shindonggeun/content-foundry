package foundry.domainlayer.provider.domain.model

import foundry.global.hash.stableHash
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.util.UUID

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

class ProviderRejectedException(requestKey: String, val retryAfter: Duration?) :
    RuntimeException("공급사가 요청을 접수하지 않았습니다: $requestKey")

class ProviderResponseLostException(requestKey: String) :
    RuntimeException("공급사 응답을 받지 못했습니다: $requestKey")

class ProviderUnavailableException(cause: Throwable) :
    RuntimeException("공급사 조회에 실패했습니다", cause)

class UnknownProviderRequestException(ref: ProviderRequestRef) :
    RuntimeException("공급사가 모르는 요청입니다: ${ref.value}")
