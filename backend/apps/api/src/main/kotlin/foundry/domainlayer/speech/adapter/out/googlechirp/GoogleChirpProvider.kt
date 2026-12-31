package foundry.domainlayer.speech.adapter.out.googlechirp

import foundry.domainlayer.provider.application.port.out.ProviderPort
import foundry.domainlayer.provider.domain.model.Artifact
import foundry.domainlayer.provider.domain.model.Capability
import foundry.domainlayer.provider.domain.model.PreparedRequest
import foundry.domainlayer.provider.domain.model.ProviderRejectedException
import foundry.domainlayer.provider.domain.model.ProviderRequest
import foundry.domainlayer.provider.domain.model.ProviderRequestRef
import foundry.domainlayer.provider.domain.model.ProviderResponseLostException
import foundry.domainlayer.provider.domain.model.ProviderResult
import foundry.domainlayer.provider.domain.model.ProviderStatus
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.provider.domain.model.SpeechInput
import foundry.domainlayer.provider.domain.model.Submission
import foundry.domainlayer.provider.domain.model.UnknownProviderRequestException
import foundry.domainlayer.provider.domain.model.UsageOutcome
import foundry.domainlayer.provider.domain.model.UsageReceipt
import foundry.domainlayer.provider.domain.model.UsageUnit
import foundry.domainlayer.provider.domain.model.requireReadable
import foundry.domainlayer.provider.domain.model.speechCharacters
import foundry.domainlayer.speech.domain.model.readWav
import foundry.global.hash.stableHash
import foundry.global.transaction.requireNoTransaction
import tools.jackson.core.JacksonException
import tools.jackson.core.StreamReadConstraints
import tools.jackson.core.json.JsonFactory
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.json.JsonMapper
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/** 이 모듈에는 인증 정보와 운영 전송 구현이 없다. 테스트에서만 루프백 서버에 연결한다. */
internal interface SpeechTransport {
    /** 요청 시작부터 본문 끝까지 제한 시간을 두고, 다시 보내지 않는다. 본문은 [maxBytes] 를 넘는지 알 만큼만 읽는다. */
    fun post(path: String, body: ByteArray, maxBytes: Int): SpeechReply
}

internal class SpeechReply(val status: Int, val body: ByteArray, val retryAfter: String? = null)

internal class DuplicateSpeechSubmitException : IllegalStateException("같은 음성 요청을 다시 제출했습니다")

/**
 * Chirp 3 HD. 응답에 음성이 바로 오고 공급사에는 다시 물을 곳이 없다.
 * 접수 기록과 음성은 이 인스턴스의 메모리에만 두고, 합이 [maxHeldBytes] 를 넘으면 오래된 것부터 버린다. 방금 받은 것은 남긴다.
 */
internal class GoogleChirpProvider(
    private val transport: SpeechTransport,
    private val clock: Clock,
    private val maxHeldBytes: Long = MAX_REPLY_BYTES.toLong(),
) : ProviderPort {
    private class Speech(val submission: Submission, val wav: ByteArray, val receipt: UsageReceipt)

    /** 결과를 버린 뒤에도 같은 키를 보내지 않게 지우지 않는다. */
    private val attempted = ConcurrentHashMap.newKeySet<String>()
    private val completed = LinkedHashMap<ProviderRequestRef, Speech>()

    override fun capabilities() = setOf(Capability.SPEECH)

    override fun prepare(request: ProviderRequest): PreparedRequest {
        val input = request.input
        require(request.requestKey.isNotBlank() && input is SpeechInput) { "요청 키와 음성 입력이 필요합니다" }
        require(input.voiceId in VOICES) { "등록되지 않은 음색입니다" }
        requireReadable(input.spokenText)
        val characters = speechCharacters(input.spokenText).toBigDecimal()
        return PreparedRequest(request, characters, UsageUnit.CHARACTERS, PROVIDER, SourceMode.OFFICIAL_API, MODEL)
    }

    override fun submit(prepared: PreparedRequest): Submission {
        requireNoTransaction()
        require(prepared == prepare(prepared.request)) { "음성 요청의 제출 설정이 일치하지 않습니다" }
        val key = prepared.requestKey
        val body = requestBody(prepared.request.input as SpeechInput)
        if (!attempted.add(key)) throw DuplicateSpeechSubmitException()
        val reply = try {
            transport.post(PATH, body, MAX_REPLY_BYTES)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw ProviderResponseLostException(key)
        } catch (_: Exception) {
            // 원인에 주소나 본문이 섞일 수 있어 붙이지 않는다
            throw ProviderResponseLostException(key)
        }
        if (reply.status in REJECTED) {
            throw ProviderRejectedException(key, reply.retryAfter?.takeIf { reply.status == 429 }?.let(::seconds))
        }
        val wav = reply.takeIf { it.status == 200 }?.let { readAudio(it.body) } ?: throw ProviderResponseLostException(key)
        val now = clock.instant()
        val speech = Speech(Submission(requestRef(key), key, prepared.inputHash, now), wav, receipt(prepared, now))
        keep(speech)
        return speech.submission
    }

    private fun keep(speech: Speech) = synchronized(completed) {
        completed[speech.submission.ref] = speech
        while (completed.size > 1 && completed.values.sumOf { it.wav.size.toLong() } > maxHeldBytes) {
            completed.pollFirstEntry()
        }
    }

    override fun find(requestKey: String): Submission? = synchronized(completed) { completed[requestRef(requestKey)] }?.submission

    override fun poll(ref: ProviderRequestRef): ProviderStatus {
        lookup(ref)
        return ProviderStatus.SUCCEEDED
    }

    override fun collect(ref: ProviderRequestRef): ProviderResult {
        val speech = lookup(ref)
        return ProviderResult(listOf(Artifact("audio/wav", speech.wav.copyOf())), speech.receipt)
    }

    private fun lookup(ref: ProviderRequestRef): Speech =
        synchronized(completed) { completed[ref] } ?: throw UnknownProviderRequestException(ref)

    private fun requestBody(input: SpeechInput): ByteArray = json.writeValueAsBytes(
        linkedMapOf(
            "input" to mapOf("text" to input.spokenText),
            "voice" to linkedMapOf("languageCode" to LANGUAGE, "name" to "$LANGUAGE-Chirp3-HD-${VOICES.getValue(input.voiceId)}"),
            "audioConfig" to mapOf("audioEncoding" to "LINEAR16"),
        ),
    )

    /** 열 수 없는 음성이면 null. 값은 치렀을 수 있다. */
    private fun readAudio(body: ByteArray): ByteArray? {
        if (body.size > MAX_REPLY_BYTES) return null
        return try {
            val encoded = json.readTree(body)?.takeIf { it.isObject }?.get("audioContent")?.takeIf { it.isString } ?: return null
            Base64.getDecoder().decode(encoded.stringValue()).also(::readWav)
        } catch (_: JacksonException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /** 보낸 글자 수가 과금 단위다. 무료 한도 안인지는 응답에 없어 현금을 비운다. */
    private fun receipt(prepared: PreparedRequest, now: Instant) = UsageReceipt(
        requestKey = prepared.requestKey,
        provider = prepared.provider,
        capability = Capability.SPEECH,
        unit = prepared.unit,
        estimatedMax = prepared.estimatedMax,
        actual = prepared.estimatedMax,
        outcome = UsageOutcome.SETTLED,
        sourceMode = prepared.sourceMode,
        observedAt = now,
        cashAmount = null,
        currency = null,
    )

    private fun seconds(header: String): Duration? =
        header.trim().takeIf { text -> text.all { it in '0'..'9' } }?.toLongOrNull()?.let(Duration::ofSeconds)

    private companion object {
        const val PATH = "/v1/text:synthesize"
        const val PROVIDER = "GOOGLE"
        const val MODEL = "chirp3-hd"
        const val LANGUAGE = "ko-KR"

        /** 24kHz 로 8분이 넘는 음성까지 받는다. 1000자를 천천히 읽어도 남는다. */
        const val MAX_REPLY_BYTES = 32 * 1024 * 1024
        val REJECTED = setOf(400, 401, 403, 422, 429)

        /** 우리 ID 에서 공급사의 음색 이름으로. */
        val VOICES = listOf(
            "Achernar", "Achird", "Algenib", "Algieba", "Alnilam", "Aoede", "Autonoe", "Callirrhoe", "Charon", "Despina",
            "Enceladus", "Erinome", "Fenrir", "Gacrux", "Iapetus", "Kore", "Laomedeia", "Leda", "Orus", "Pulcherrima",
            "Puck", "Rasalgethi", "Sadachbia", "Sadaltager", "Schedar", "Sulafat", "Umbriel", "Vindemiatrix", "Zephyr",
            "Zubenelgenubi",
        ).associateBy { "chirp3-hd-${it.lowercase()}" }

        val json: JsonMapper = JsonMapper.builder(
            JsonFactory.builder().streamReadConstraints(
                StreamReadConstraints.builder().maxNestingDepth(16).maxTokenCount(4096).maxStringLength(MAX_REPLY_BYTES).build(),
            ).build(),
        ).enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY, DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build()

        fun requestRef(key: String) = ProviderRequestRef("google-chirp-${stableHash(key)}")
    }
}
