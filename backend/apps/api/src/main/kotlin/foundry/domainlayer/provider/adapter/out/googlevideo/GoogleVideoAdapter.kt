package foundry.domainlayer.provider.adapter.out.googlevideo

import foundry.domainlayer.provider.domain.model.ProviderRejectedException
import foundry.domainlayer.provider.domain.model.ProviderRequestRef
import foundry.domainlayer.provider.domain.model.ProviderResponseLostException
import foundry.domainlayer.provider.domain.model.ProviderStatus
import foundry.domainlayer.provider.domain.model.ProviderUnavailableException
import foundry.domainlayer.provider.domain.model.Submission
import foundry.domainlayer.provider.domain.model.UnknownProviderRequestException
import foundry.global.hash.sha256Hex
import foundry.global.hash.stableHash
import foundry.global.transaction.requireNoTransaction
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.IOException
import java.time.Clock
import java.util.concurrent.atomic.AtomicBoolean

private const val INTERACTIONS = "/v1beta/interactions"
private const val MODEL = "gemini-omni-1.2-flash"
private val json = JsonMapper.builder().build()
private val interactionId = Regex("[a-zA-Z0-9_-]{1,200}")
private val fileName = Regex("files/[a-zA-Z0-9_-]{1,128}")

/** 이 모듈에는 인증 정보와 운영 전송 구현이 없다. 테스트에서만 루프백 서버에 연결한다. */
internal interface VideoTransport {
    fun post(path: String, body: ByteArray): VideoReply
    fun get(path: String, maxBytes: Int): VideoReply
}

internal class VideoReply(val status: Int, val body: ByteArray)

internal enum class VideoFailure { POLICY, QUOTA, CANCELLED, GENERATION, FILE }

/** 재조회에 필요한 요청 규격은 공급사가 응답한 길이가 아니라 제출한 길이다. */
internal class VideoReceipt(val submission: Submission, val durationMs: Int) {
    init {
        require(durationMs in 3000..15000 && durationMs % 1000 == 0)
    }
}
internal sealed class VideoProgress(val status: ProviderStatus) {
    data object Generating : VideoProgress(ProviderStatus.ACCEPTED)
    class Processing(val file: String, val receipt: VideoReceipt) : VideoProgress(ProviderStatus.ACCEPTED)
    class Ready(val file: String, bytes: ByteArray) : VideoProgress(ProviderStatus.SUCCEEDED) {
        private val verified = bytes.copyOf()
        fun bytes(): ByteArray = verified.copyOf()
    }
    class Failed(val reason: VideoFailure) : VideoProgress(ProviderStatus.FAILED)
}

/** 네트워크 호출 전에 직렬화해 원본 배열의 변경과 소수 초 반올림을 막는다. */
internal class VideoSubmission(
    val requestKey: String,
    prompt: String,
    image: ByteArray,
    mimeType: String,
    val durationMs: Int,
    aspectRatio: String,
    resolution: String,
) {
    private val attempted = AtomicBoolean()
    private val body: ByteArray
    val inputHash: String

    init {
        require(requestKey.matches(Regex("[a-zA-Z0-9_.:-]{1,128}")))
        require(prompt.isNotBlank())
        require(image.isNotEmpty() && mimeType in setOf("image/jpeg", "image/png"))
        require(aspectRatio == "9:16" && resolution == "720p")
        require(durationMs in 3000..15000 && durationMs % 1000 == 0)
        val format = linkedMapOf(
            "type" to "video", "delivery" to "uri", "duration" to "${durationMs / 1000}s",
            "aspect_ratio" to aspectRatio, "resolution" to resolution,
        )
        val input = listOf(
            mapOf("type" to "image", "mime_type" to mimeType, "data" to image),
            mapOf("type" to "text", "text" to prompt),
        )
        body = json.writeValueAsBytes(
            linkedMapOf("model" to MODEL, "background" to true, "store" to true, "input" to input, "response_format" to format),
        )
        inputHash = stableHash("google-video-v1", sha256Hex(body))
    }

    fun takeBody(): ByteArray {
        check(attempted.compareAndSet(false, true)) { "이미 제출을 시도했습니다. 접수 기록을 대조하세요" }
        return body
    }
}

internal class GoogleVideoAdapter(
    private val transport: VideoTransport,
    private val clock: Clock,
    private val ffprobe: String = "ffprobe",
) {
    fun submit(request: VideoSubmission): VideoReceipt {
        requireNoTransaction()
        val body = request.takeBody()
        val key = request.requestKey
        val reply = try {
            transport.post(INTERACTIONS, body)
        } catch (_: IOException) {
            throw ProviderResponseLostException(key)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw ProviderResponseLostException(key)
        }
        if (reply.status in setOf(400, 401, 403, 422, 429)) throw ProviderRejectedException(key, null)
        val id = reply.document()?.path("id")?.stringValue(null)
        if (id == null || !interactionId.matches(id)) throw ProviderResponseLostException(key)
        return VideoReceipt(Submission(ProviderRequestRef(id), key, request.inputHash, clock.instant()), request.durationMs)
    }

    /** 재시작 뒤에도 저장한 interaction ID로 조회한다. 여기서는 절대로 POST하지 않는다. */
    fun poll(receipt: VideoReceipt): VideoProgress {
        val ref = receipt.submission.ref
        require(interactionId.matches(ref.value))
        val interaction = read("$INTERACTIONS/${ref.value}", ref)
        if (interaction.path("id").stringValue(null) != ref.value) unavailable()
        return when (interaction.path("status").stringValue(null)) {
            "in_progress" -> VideoProgress.Generating
            "cancelled" -> VideoProgress.Failed(VideoFailure.CANCELLED)
            "failed" -> VideoProgress.Failed(failure(interaction))
            "completed" -> {
                val name = outputFile(interaction)
                if (!fileName.matches(name)) unavailable()
                VideoProgress.Processing(name, receipt)
            }
            else -> unavailable()
        }
    }

    fun checkFile(pending: VideoProgress.Processing): VideoProgress {
        require(fileName.matches(pending.file))
        val file = read("/v1beta/${pending.file}")
        if (file.path("name").stringValue(null) != pending.file) unavailable()
        return when (file.path("state").stringValue(null)) {
            "PROCESSING" -> pending
            "ACTIVE" -> if (file.path("mimeType").stringValue(null) == "video/mp4") {
                download(pending)
            } else {
                VideoProgress.Failed(VideoFailure.FILE)
            }
            "FAILED" -> VideoProgress.Failed(VideoFailure.FILE)
            else -> unavailable()
        }
    }

    private fun download(pending: VideoProgress.Processing): VideoProgress {
        val reply = get("/download/v1beta/${pending.file}:download?alt=media", MAX_VIDEO_BYTES)
        if (reply.status != 200) unavailable()
        return if (validVideo(reply.body, pending.receipt.durationMs, ffprobe)) {
            VideoProgress.Ready(pending.file, reply.body)
        } else VideoProgress.Failed(VideoFailure.FILE)
    }

    private fun get(path: String, maxBytes: Int): VideoReply {
        requireNoTransaction()
        return try {
            transport.get(path, maxBytes)
        } catch (_: IOException) {
            unavailable()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            unavailable()
        }
    }

    private fun read(path: String, ref: ProviderRequestRef? = null): JsonNode {
        val reply = get(path, 256 * 1024)
        if (reply.status == 404 && ref != null) throw UnknownProviderRequestException(ref)
        return reply.document() ?: unavailable()
    }

    private fun failure(interaction: JsonNode): VideoFailure {
        val codes = interaction.path("errors").values().map { it.path("code").stringValue("") }
        return when {
            codes.any { it in setOf("SAFETY", "POLICY_VIOLATION", "PROHIBITED_CONTENT") } -> VideoFailure.POLICY
            "RESOURCE_EXHAUSTED" in codes -> VideoFailure.QUOTA
            else -> VideoFailure.GENERATION
        }
    }

    private fun outputFile(interaction: JsonNode): String {
        val videos = interaction.path("steps").values()
            .filter { it.path("type").stringValue("") == "model_output" }
            .flatMap { it.path("content").values() }
            .filter { it.path("type").stringValue("") == "video" }
        val output = if (videos.isEmpty()) interaction.path("output_video") else videos.singleOrNull() ?: unavailable()
        return output.path("uri").stringValue(null) ?: unavailable()
    }

    private fun VideoReply.document(): JsonNode? {
        if (status !in 200..299 || body.size > 256 * 1024) return null
        return try {
            json.readTree(body)?.takeIf { it.isObject }
        } catch (_: tools.jackson.core.JacksonException) {
            null
        }
    }

    private fun unavailable(): Nothing =
        throw ProviderUnavailableException(IOException("영상 조회 응답을 확인할 수 없습니다"))
}
