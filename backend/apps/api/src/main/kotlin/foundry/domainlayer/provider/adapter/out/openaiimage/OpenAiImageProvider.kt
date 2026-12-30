package foundry.domainlayer.provider.adapter.out.openaiimage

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
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.provider.domain.model.Submission
import foundry.domainlayer.provider.domain.model.UnknownProviderRequestException
import foundry.domainlayer.provider.domain.model.UsageOutcome
import foundry.domainlayer.provider.domain.model.UsageReceipt
import foundry.domainlayer.provider.domain.model.UsageUnit
import foundry.global.hash.stableHash
import tools.jackson.core.JacksonException
import tools.jackson.core.StreamReadConstraints
import tools.jackson.core.json.JsonFactory
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

internal class OpenAiImageDuplicateSubmitException :
    IllegalStateException("같은 이미지 요청을 다시 제출했습니다")

internal class OpenAiImageQuotaExhaustedException :
    RuntimeException("이미지 공급사의 크레딧 또는 결제 한도에 도달했습니다")

internal class OpenAiImagePermanentRefusalException :
    RuntimeException("이미지 공급사가 요청을 영구적으로 거절했습니다")

internal data class OpenAiImageTokenUsage(val inputTokens: Long?, val outputTokens: Long?, val totalTokens: Long?)

/** 로컬 가짜 서버로 이미지 계약을 확인한다. 접수 기록과 산출물은 이 인스턴스의 메모리에만 둔다. */
internal class OpenAiImageProvider(
    port: Int,
    fakeCredential: String,
    private val model: String,
    private val quality: String,
    private val estimatedMaxUsd: BigDecimal,
    timeout: Duration = Duration.ofSeconds(10),
    private val clock: Clock = Clock.systemUTC(),
) : ProviderPort {
    init {
        require(model.isNotBlank()) { "이미지 모델이 필요합니다" }
        require(quality in setOf("low", "medium", "high", "auto")) { "이미지 품질 설정이 올바르지 않습니다" }
        require(
            estimatedMaxUsd.signum() > 0 && estimatedMaxUsd.precision().toLong() - estimatedMaxUsd.scale() <= 12 &&
                estimatedMaxUsd.stripTrailingZeros().scale() <= 9,
        ) {
            "USD 상한은 정수 12자리와 소수 9자리 안의 양수여야 합니다"
        }
    }

    private val http = LoopbackImageHttp(port, fakeCredential, timeout)
    private val submitLock = Any()
    private val attempted = mutableSetOf<String>()
    private var quotaExhausted = false
    private val completed = ConcurrentHashMap<ProviderRequestRef, CompletedImage>()

    override fun capabilities() = setOf(Capability.IMAGE)

    override fun prepare(request: ProviderRequest): PreparedRequest {
        require(request.requestKey.isNotBlank()) { "요청 키가 필요합니다" }
        val input = request.input
        require(input is ImageInput && input.width == WIDTH && input.height == HEIGHT && input.prompt.isNotBlank()) {
            "1024x1536 크기와 프롬프트를 지정한 이미지 요청이 필요합니다"
        }
        return PreparedRequest(request, estimatedMaxUsd, UsageUnit.USD, PROVIDER, SourceMode.OFFICIAL_API, model)
    }

    override fun submit(prepared: PreparedRequest): Submission {
        val expected = prepare(prepared.request)
        require(
            prepared.copy(estimatedMax = expected.estimatedMax) == expected &&
                prepared.estimatedMax.compareTo(expected.estimatedMax) == 0,
        ) { "이미지 요청의 제출 설정이 일치하지 않습니다" }
        val input = prepared.request.input as ImageInput
        // 한 호출씩 보내면 크레딧 소진 응답을 확인한 뒤 새 키도 보낼 수 없다.
        return synchronized(submitLock) {
            val key = prepared.requestKey
            if (key in attempted) throw OpenAiImageDuplicateSubmitException()
            if (quotaExhausted) throw OpenAiImageQuotaExhaustedException()
            val ref = requestRef(key)
            val submission = Submission(ref, key, prepared.inputHash, clock.instant())
            val body = try {
                json.writeValueAsBytes(requestBody(input))
            } catch (_: JacksonException) {
                throw IllegalArgumentException("이미지 요청을 JSON 으로 만들 수 없습니다")
            }
            attempted.add(key)
            val reply = http.post(body, ref)
            val root = readObject(reply.body)
            if (reply.status != 200) handleRefusal(reply, root, ref)
            val png = readImage(root) ?: throw ProviderResponseLostException(ref.value)
            val receipt = UsageReceipt(
                requestKey = key,
                provider = PROVIDER,
                capability = Capability.IMAGE,
                unit = UsageUnit.USD,
                estimatedMax = estimatedMaxUsd,
                actual = null,
                outcome = UsageOutcome.UNKNOWN,
                sourceMode = SourceMode.OFFICIAL_API,
                observedAt = clock.instant(),
                cashAmount = null,
                currency = null,
            )
            completed[ref] = CompletedImage(submission, png, receipt, readTokenUsage(root))
            submission
        }
    }

    override fun find(requestKey: String): Submission? = completed[requestRef(requestKey)]?.submission

    override fun poll(ref: ProviderRequestRef): ProviderStatus {
        lookup(ref)
        return ProviderStatus.SUCCEEDED
    }

    override fun collect(ref: ProviderRequestRef): ProviderResult {
        val image = lookup(ref)
        return ProviderResult(listOf(Artifact("image/png", image.png.copyOf())), image.receipt)
    }

    fun tokenUsage(ref: ProviderRequestRef): OpenAiImageTokenUsage? = lookup(ref).tokens

    private fun lookup(ref: ProviderRequestRef): CompletedImage =
        completed[ref] ?: throw UnknownProviderRequestException(ProviderRequestRef("openai-image-unknown"))

    private fun requestBody(input: ImageInput) = mapOf(
        "model" to model,
        "prompt" to input.prompt + PROMPT_SUFFIX,
        "size" to "${WIDTH}x$HEIGHT",
        "quality" to quality,
        "n" to 1,
        "output_format" to "png",
    )

    private fun handleRefusal(reply: LoopbackImageReply, root: JsonNode?, ref: ProviderRequestRef): Nothing {
        val error = root?.get("error")
        val codes = listOfNotNull(error?.text("code"), error?.text("type"))
        if (reply.status in 400..499 && codes.any { it in QUOTA_ERRORS }) {
            quotaExhausted = true
            throw OpenAiImageQuotaExhaustedException()
        }
        if (reply.status == 429 && "rate_limit_exceeded" in codes) {
            throw ProviderRejectedException(ref.value, retryAfter(reply.retryAfter))
        }
        if (reply.status in PERMANENT_STATUSES) throw OpenAiImagePermanentRefusalException()
        throw ProviderResponseLostException(ref.value)
    }

    private fun retryAfter(value: String?): Duration? {
        val header = value?.trim() ?: return null
        if (header.all { it in '0'..'9' }) return header.toLongOrNull()?.let(Duration::ofSeconds)
        return try {
            Duration.between(clock.instant(), ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant())
                .coerceAtLeast(Duration.ZERO)
        } catch (_: DateTimeParseException) {
            null
        }
    }

    private fun readImage(root: JsonNode?): ByteArray? {
        val data = root?.get("data")?.takeIf { it.isArray && it.size() == 1 } ?: return null
        val encoded = data[0]?.text("b64_json") ?: return null
        return try {
            Base64.getDecoder().decode(encoded).takeIf { isImagePng(it, WIDTH, HEIGHT) }
        } catch (_: Exception) {
            // 파서 오류에 응답 본문이 섞일 수 있다.
            null
        }
    }

    private fun readObject(bytes: ByteArray): JsonNode? = try {
        json.readTree(bytes)?.takeIf { it.isObject }
    } catch (_: JacksonException) {
        null
    }

    private fun readTokenUsage(root: JsonNode?): OpenAiImageTokenUsage? {
        val usage = root?.get("usage") ?: return null
        val input = usage.nonnegativeLong("input_tokens")
        val output = usage.nonnegativeLong("output_tokens")
        val total = usage.nonnegativeLong("total_tokens")
        return if (input == null && output == null && total == null) null else OpenAiImageTokenUsage(input, output, total)
    }

    private fun JsonNode.text(field: String): String? = get(field)?.takeIf { it.isString }?.stringValue()

    private fun JsonNode.nonnegativeLong(field: String): Long? = get(field)
        ?.takeIf { it.isIntegralNumber && it.canConvertToLong() }
        ?.longValue()?.takeIf { it >= 0 }

    private class CompletedImage(
        val submission: Submission,
        val png: ByteArray,
        val receipt: UsageReceipt,
        val tokens: OpenAiImageTokenUsage?,
    )

    private companion object {
        const val WIDTH = 1024
        const val HEIGHT = 1536
        const val PROVIDER = "OPENAI"
        const val PROMPT_SUFFIX = "\n\nVertical image. No text, captions, letters, numbers, logos, or overlays. Leave room for subtitles."
        val PERMANENT_STATUSES = setOf(400, 401, 402, 403, 404, 405, 413, 415, 422)
        val QUOTA_ERRORS = setOf("insufficient_quota", "billing_hard_limit_reached", "billing_hard_limit_exceeded")
        val json: JsonMapper = JsonMapper.builder(
            JsonFactory.builder().streamReadConstraints(
                StreamReadConstraints.builder().maxNestingDepth(16).maxTokenCount(4096).build(),
            ).build(),
        ).enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY, DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build()

        fun requestRef(key: String) = ProviderRequestRef("openai-image-${stableHash(key)}")
    }
}
