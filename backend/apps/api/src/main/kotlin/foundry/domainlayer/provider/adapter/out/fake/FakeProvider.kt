package foundry.domainlayer.provider.adapter.out.fake

import foundry.domainlayer.provider.application.port.out.ProviderPort
import foundry.domainlayer.provider.domain.model.Artifact
import foundry.domainlayer.provider.domain.model.Capability
import foundry.domainlayer.provider.domain.model.ImageInput
import foundry.domainlayer.provider.domain.model.PreparedRequest
import foundry.domainlayer.provider.domain.model.ProviderRejectedException
import foundry.domainlayer.provider.domain.model.ProviderRequest
import foundry.domainlayer.provider.domain.model.ProviderRequestRef
import foundry.domainlayer.provider.domain.model.ProviderResponseLostException
import foundry.domainlayer.provider.domain.model.ProviderResult
import foundry.domainlayer.provider.domain.model.ProviderStatus
import foundry.domainlayer.provider.domain.model.ResearchInput
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.provider.domain.model.SpeechInput
import foundry.domainlayer.provider.domain.model.Submission
import foundry.domainlayer.provider.domain.model.UnknownProviderRequestException
import foundry.domainlayer.provider.domain.model.UsageOutcome
import foundry.domainlayer.provider.domain.model.UsageReceipt
import foundry.domainlayer.provider.domain.model.UsageUnit
import foundry.domainlayer.provider.domain.model.requireReadable
import foundry.domainlayer.provider.domain.model.speechCharacters
import foundry.global.hash.stableHash
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** 같은 요청 키로 두 번 제출했다. 호출한 쪽의 버그다. */
class DuplicateSubmitException(requestKey: String) :
    RuntimeException("같은 요청 키로 다시 제출했습니다: $requestKey")

/**
 * 외부 호출 없이 같은 요청에 항상 같은 결과를 내는 공급사. 시계, 난수, 네트워크, 파일을 쓰지 않는다.
 * 접수 기록은 메모리에만 있어 프로세스를 다시 시작하면 사라진다.
 */
class FakeProvider(
    private val scenario: Scenario = Scenario.SUCCEED,
    private val model: String = "fake",
) : ProviderPort {
    enum class Scenario {
        SUCCEED,

        /** 접수한 뒤 실패로 끝난다. */
        FAIL,

        /** 접수했지만 끝나지 않는다. */
        STAY_ACCEPTED,

        /** 접수하지 않고 거절한다. */
        REJECT,

        /** 요청이 공급사에 닿기 전에 끊긴다. 접수 기록이 없다. */
        LOSE_REQUEST,

        /** 접수한 뒤 응답만 잃는다. 접수 기록이 있다. */
        LOSE_RESPONSE,
    }

    private class Accepted(val prepared: PreparedRequest, val submission: Submission)

    private val submits = ConcurrentHashMap<String, Int>()
    private val accepted = ConcurrentHashMap<String, Accepted>()

    /** 거절, 유실, 중복을 포함해 [submit] 이 불린 횟수. */
    fun submitCount(requestKey: String): Int = submits[requestKey] ?: 0

    override fun capabilities() = setOf(Capability.RESEARCH, Capability.IMAGE, Capability.SPEECH)

    override fun prepare(request: ProviderRequest): PreparedRequest = when (val input = request.input) {
        is ResearchInput -> prepared(request, BigDecimal(2), UsageUnit.CREDITS)
        is ImageInput -> prepared(request, BigDecimal(1), UsageUnit.IMAGES)
        is SpeechInput -> {
            require(input.voiceId == VOICE_ID) { "가짜 공급사에 없는 음색입니다" }
            requireReadable(input.spokenText)
            prepared(request, speechCharacters(input.spokenText).toBigDecimal(), UsageUnit.CHARACTERS)
        }
    }

    private fun prepared(request: ProviderRequest, estimatedMax: BigDecimal, unit: UsageUnit) =
        PreparedRequest(request, estimatedMax, unit, provider = "FAKE", sourceMode = SourceMode.MOCK, model = model)

    override fun submit(prepared: PreparedRequest): Submission {
        val key = prepared.requestKey
        // merge 는 원자적이라 동시에 불려도 하나만 1 을 받는다
        if (submits.merge(key, 1, Int::plus) != 1) throw DuplicateSubmitException(key)
        if (scenario == Scenario.REJECT) throw ProviderRejectedException(key, RETRY_AFTER)
        if (scenario == Scenario.LOSE_REQUEST) throw ProviderResponseLostException(key)
        val ref = ProviderRequestRef("fake-${seed(prepared)}")
        val submission = Submission(ref, key, prepared.inputHash, prepared.request.requestedAt)
        accepted[key] = Accepted(prepared, submission)
        if (scenario == Scenario.LOSE_RESPONSE) throw ProviderResponseLostException(key)
        return submission
    }

    override fun poll(ref: ProviderRequestRef): ProviderStatus {
        lookup(ref)
        return when (scenario) {
            Scenario.FAIL -> ProviderStatus.FAILED
            Scenario.STAY_ACCEPTED -> ProviderStatus.ACCEPTED
            else -> ProviderStatus.SUCCEEDED
        }
    }

    override fun collect(ref: ProviderRequestRef): ProviderResult {
        val status = poll(ref)
        check(status != ProviderStatus.ACCEPTED) { "아직 끝나지 않은 요청입니다: ${ref.value}" }
        val prepared = lookup(ref).prepared
        if (status == ProviderStatus.FAILED) return ProviderResult(emptyList(), receipt(prepared, BigDecimal.ZERO))
        val artifact = when (val input = prepared.request.input) {
            is ResearchInput -> claimPack(input, seed(prepared))
            is ImageInput -> image(input, seed(prepared))
            is SpeechInput -> silence(input)
        }
        val actual = if (prepared.unit == UsageUnit.CHARACTERS) prepared.estimatedMax else BigDecimal.ONE
        return ProviderResult(listOf(artifact), receipt(prepared, actual))
    }

    override fun find(requestKey: String): Submission? = accepted[requestKey]?.submission

    private fun lookup(ref: ProviderRequestRef): Accepted =
        accepted.values.find { it.submission.ref == ref } ?: throw UnknownProviderRequestException(ref)

    /** 등록된 출처가 없으므로 근거를 비운다. 주장은 항상 UNVERIFIED 다. */
    private fun claimPack(input: ResearchInput, seed: String): Artifact {
        val claim = mapOf(
            "claimId" to uuid(seed),
            "version" to 1,
            "statement" to "모의 주장: ${input.question}",
            "scope" to "가짜 공급사 결과이며 사실이 아니다",
            "type" to "ASSUMPTION",
            "evidence" to emptyList<Any>(),
            "verificationStatus" to "UNVERIFIED",
        )
        val pack = mapOf(
            "schemaVersion" to 1,
            "topicId" to input.topicId,
            "researchRevision" to input.researchRevision,
            "claims" to listOf(claim),
        )
        return Artifact("application/json", json.writeValueAsBytes(pack))
    }

    /** 요청마다 색이 다른 단색 그림. */
    private fun image(input: ImageInput, seed: String): Artifact {
        val svg = """<svg xmlns="http://www.w3.org/2000/svg" width="${input.width}" height="${input.height}">""" +
            """<rect width="100%" height="100%" fill="#${seed.take(6)}"/></svg>"""
        return Artifact("image/svg+xml", svg.toByteArray())
    }

    /** 48kHz 16비트 모노 무음. 길이는 speech 의 FakeSpeech 와 같게 200ms 에 글자마다 100ms 를 더한다. */
    private fun silence(input: SpeechInput): Artifact {
        val dataSize = (200 + 100 * speechCharacters(input.spokenText)) * 48 * 2
        val wav = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
        wav.put("RIFF".toByteArray()).putInt(36 + dataSize).put("WAVEfmt ".toByteArray()).putInt(16)
        wav.putShort(1).putShort(1).putInt(48_000).putInt(96_000).putShort(2).putShort(16)
        wav.put("data".toByteArray()).putInt(dataSize)
        return Artifact("audio/wav", wav.array())
    }

    private fun receipt(prepared: PreparedRequest, actual: BigDecimal) = UsageReceipt(
        requestKey = prepared.requestKey,
        provider = prepared.provider,
        capability = prepared.request.input.capability,
        unit = prepared.unit,
        estimatedMax = prepared.estimatedMax,
        actual = actual,
        outcome = UsageOutcome.SETTLED,
        sourceMode = prepared.sourceMode,
        observedAt = prepared.request.requestedAt,
        cashAmount = BigDecimal.ZERO,
        currency = "USD",
    )

    private fun seed(prepared: PreparedRequest) = stableHash(prepared.requestKey, prepared.inputHash)

    private fun uuid(hex: String) =
        UUID(hex.substring(0, 16).toULong(16).toLong(), hex.substring(16, 32).toULong(16).toLong())

    private companion object {
        /** channel 의 VOICE_IDS 와 같은 ID 다. 다른 음색을 이것으로 대신하지 않는다. */
        const val VOICE_ID = "fake-ko"
        val RETRY_AFTER: Duration = Duration.ofSeconds(30)
        val json: JsonMapper = JsonMapper.builder().build()
    }
}
