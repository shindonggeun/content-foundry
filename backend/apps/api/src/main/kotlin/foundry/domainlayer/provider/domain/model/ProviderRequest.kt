package foundry.domainlayer.provider.domain.model

import foundry.global.hash.stableHash
import foundry.global.validation.MULTI_LINE_TEXT
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.util.UUID

enum class Capability { RESEARCH, IMAGE, VIDEO, SPEECH }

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

/** 시험용 공급사가 한 번에 만드는 가장 긴 영상. 어댑터가 거절하는 값이고, 접수도 이 값으로 그림을 사기 전에 거른다. */
const val FAKE_MAX_VIDEO_MS = 15_000

/** [image] 에서 시작하는 소리 없는 영상. 해시에는 그림의 바이트 대신 SHA-256 을 넣는다. */
data class VideoInput(val prompt: String, val image: Artifact, val width: Int, val height: Int, val durationMs: Int) :
    ProviderInput {
    override val capability get() = Capability.VIDEO
    override val inputHash
        get() = stableHash(capability.name, prompt, image.sha256, width.toString(), height.toString(), durationMs.toString())
}

/** [voiceId] 는 공급사의 음색 이름이 아니라 우리가 붙인 ID 다. 화면 문구는 넣지 않는다. */
data class SpeechInput(val voiceId: String, val spokenText: String) : ProviderInput {
    override val capability get() = Capability.SPEECH
    override val inputHash get() = stableHash(capability.name, voiceId, spokenText)
}

/** 음성의 과금 글자 수. 공백과 줄바꿈도 센다. 예산 미리보기(GenerationPlanPreview)와 같은 규칙이다. */
fun speechCharacters(spokenText: String): Int = spokenText.codePointCount(0, spokenText.length)

/** 음성 공급사가 받는 문구인가. 읽을 것이 없는 기호뿐인 문구에 요청을 쓰지 않는다. 줄을 계획할 때도 본다. */
fun isReadable(spokenText: String): Boolean =
    speechCharacters(spokenText) in 1..1000 && MULTI_LINE_TEXT.matches(spokenText) &&
        spokenText.codePoints().anyMatch(Character::isLetterOrDigit)

/** 음성 공급사가 예약하기 전에 부른다. 가짜로 통과한 문구가 실제 공급사에서 막히지 않게 규칙을 함께 쓴다. */
fun requireReadable(spokenText: String) = require(isReadable(spokenText)) { "읽는 문구는 글자나 숫자가 있는 1~1000자입니다" }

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
