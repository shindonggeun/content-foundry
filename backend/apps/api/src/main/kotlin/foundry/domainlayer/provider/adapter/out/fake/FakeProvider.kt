package foundry.domainlayer.provider.adapter.out.fake

import foundry.domainlayer.provider.application.port.out.ProviderPort
import foundry.domainlayer.provider.domain.model.Artifact
import foundry.domainlayer.provider.domain.model.Capability
import foundry.domainlayer.provider.domain.model.FAKE_MAX_VIDEO_MS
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
import foundry.domainlayer.provider.domain.model.VideoInput
import foundry.domainlayer.provider.domain.model.requireReadable
import foundry.domainlayer.provider.domain.model.speechCharacters
import foundry.global.hash.stableHash
import tools.jackson.databind.json.JsonMapper
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.math.BigDecimal
import java.math.RoundingMode
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.imageio.ImageIO

/** 같은 요청 키로 두 번 제출했다. 호출한 쪽의 버그다. */
class DuplicateSubmitException(requestKey: String) :
    RuntimeException("같은 요청 키로 다시 제출했습니다: $requestKey")

/**
 * 외부 호출 없이 같은 요청에 항상 같은 결과를 내는 공급사. 시계, 난수, 네트워크를 쓰지 않는다.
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

    override fun capabilities() = setOf(Capability.RESEARCH, Capability.IMAGE, Capability.VIDEO, Capability.SPEECH)

    override fun prepare(request: ProviderRequest): PreparedRequest = when (val input = request.input) {
        is ResearchInput -> prepared(request, BigDecimal(2), UsageUnit.CREDITS)
        is ImageInput -> {
            require(input.width in 1..MAX_IMAGE_SIDE && input.height in 1..MAX_IMAGE_SIDE) {
                "가짜 공급사의 그림은 한 변이 최대 ${MAX_IMAGE_SIDE}px 입니다"
            }
            prepared(request, BigDecimal(1), UsageUnit.IMAGES)
        }
        is VideoInput -> {
            require(input.width == VIDEO_WIDTH && input.height == VIDEO_HEIGHT && input.durationMs in 1..FAKE_MAX_VIDEO_MS) {
                "가짜 공급사의 영상은 ${VIDEO_WIDTH}x$VIDEO_HEIGHT, 최대 ${FAKE_MAX_VIDEO_MS}ms 입니다"
            }
            val seconds = input.durationMs.toBigDecimal().movePointLeft(3).setScale(0, RoundingMode.CEILING)
            prepared(request, seconds, UsageUnit.SECONDS)
        }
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
            is VideoInput -> video(seed(prepared))
            is SpeechInput -> silence(input)
        }
        val measured = prepared.unit == UsageUnit.CHARACTERS || prepared.unit == UsageUnit.SECONDS
        val actual = if (measured) prepared.estimatedMax else BigDecimal.ONE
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
        val image = BufferedImage(input.width, input.height, BufferedImage.TYPE_INT_RGB)
        image.createGraphics().apply {
            color = Color(seed.take(6).toInt(16))
            fillRect(0, 0, input.width, input.height)
            dispose()
        }
        val png = ByteArrayOutputStream()
        check(ImageIO.write(image, "png", png)) { "PNG 를 쓰는 코덱이 없습니다" }
        return Artifact("image/png", png.toByteArray())
    }

    /**
     * 요청한 길이와 관계없이 15초짜리 소리 없는 영상 하나다. 장면은 필요한 만큼만 쓴다. 화면은 모두 같고, 끝에 재생에
     * 영향이 없는 free 상자로 요청을 적어 파일은 요청마다 다르다. 어느 장면의 파일인지 시험이 가릴 수 있다.
     */
    private fun video(seed: String): Artifact {
        val mark = seed.toByteArray()
        val free = ByteBuffer.allocate(8 + mark.size).putInt(8 + mark.size).put("free".toByteArray()).put(mark)
        return Artifact("video/mp4", scene + free.array(), FAKE_MAX_VIDEO_MS)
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
        const val MAX_IMAGE_SIDE = 4_096
        const val VIDEO_WIDTH = 720
        const val VIDEO_HEIGHT = 1280

        /** 720x1280, 30fps, 15초, H.264, 소리 없음. */
        val scene: ByteArray by lazy {
            checkNotNull(FakeProvider::class.java.getResourceAsStream("/fake-scene.mp4")) { "가짜 영상이 없습니다" }
                .use { it.readBytes() }
        }
        val RETRY_AFTER: Duration = Duration.ofSeconds(30)
        val json: JsonMapper = JsonMapper.builder().build()
    }
}
