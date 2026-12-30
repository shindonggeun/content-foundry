package foundry.domainlayer.provider.adapter.out.googlevideo

import foundry.domainlayer.provider.domain.model.ProviderUnavailableException
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

internal const val MAX_VIDEO_BYTES = 32 * 1024 * 1024
private const val MAX_REPORT_BYTES = 64 * 1024
private val mapper = JsonMapper.builder().build()
private val mp4Brands = setOf("isom", "iso2", "iso4", "iso5", "iso6", "mp41", "mp42", "avc1")

/** 공급사 URL을 프로세스에 넘기지 않는다. 손상된 파일과 검사 자체가 불가능한 경우를 구분한다. */
internal fun validVideo(bytes: ByteArray, durationMs: Int, ffprobe: String): Boolean {
    if (bytes.size !in 12..MAX_VIDEO_BYTES || bytes.decodeToString(4, 8) != "ftyp") return false
    try {
        val path = Files.createTempFile("generated-", ".mp4")
        try {
            Files.write(path, bytes)
            val report = probe(path, ffprobe) ?: return false
            return report.matchesVideo(durationMs)
        } finally {
            Files.deleteIfExists(path)
        }
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        unavailable()
    } catch (_: IOException) {
        unavailable()
    }
}

private fun JsonNode.matchesVideo(durationMs: Int): Boolean {
    val format = path("format")
    if (format.at("/tags/major_brand").stringValue("") !in mp4Brands) return false
    val video = path("streams").values().singleOrNull { it.path("codec_type").stringValue("") == "video" }
        ?: return false
    if (video.at("/disposition/attached_pic").asInt(-1) != 0) return false
    if (video.path("width").asInt() != 720 || video.path("height").asInt() != 1280) return false
    if (video.path("display_aspect_ratio").stringValue("") != "9:16") return false
    if (video.path("side_data_list").values().any { it.path("rotation").asInt() != 0 }) return false
    val frames = video.path("nb_read_frames").stringValue("").toLongOrNull() ?: return false
    if (frames < 2 || video.path("nb_frames").stringValue("").toLongOrNull() != frames) return false
    // 영상 트랙이 짧아도 음성 트랙이 전체 재생 시간을 채울 수 있다.
    val expected = durationMs.toBigDecimal().movePointLeft(3)
    return listOf(video, format).all { it.path("duration").stringValue("").toBigDecimalOrNull()?.compareTo(expected) == 0 }
}

private fun probe(path: Path, ffprobe: String): JsonNode? {
    // count_frames로 끝까지 디코딩한다. 대상을 MOV 계열로 한정하고 외부 데이터 참조는 끈다.
    val process = ProcessBuilder(
        ffprobe, "-v", "error", "-threads", "1", "-max_pixels", "2073600", "-err_detect", "explode",
        "-protocol_whitelist", "file", "-f", "mov", "-enable_drefs", "0", "-use_absolute_path", "0",
        "-count_frames", "-show_entries",
        "stream=codec_type,width,height,display_aspect_ratio,duration,nb_frames,nb_read_frames:" +
            "stream_disposition=attached_pic:stream_side_data=rotation:format=duration:format_tags=major_brand",
        "-of", "json", path.toString(),
    ).redirectErrorStream(true).apply { environment().clear() }.start()
    try {
        process.outputStream.close()
        // 디코더 오류도 출력에 섞이므로 정상 JSON 한 건만 허용하고 원문은 로그에 남기지 않는다.
        val output = java.util.concurrent.FutureTask { process.inputStream.use { it.readNBytes(MAX_REPORT_BYTES + 1) } }
        Thread.startVirtualThread(output)
        if (!process.waitFor(15, TimeUnit.SECONDS)) unavailable()
        if (process.exitValue() != 0) return null
        val bytes = output.get()
        if (bytes.size > MAX_REPORT_BYTES) return null
        return mapper.reader().with(tools.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(bytes)
    } catch (_: JacksonException) {
        return null
    } catch (_: java.util.concurrent.ExecutionException) {
        unavailable()
    } finally {
        if (process.isAlive) process.destroyForcibly()
    }
}

private fun unavailable(): Nothing =
    throw ProviderUnavailableException(IOException("영상 파일을 검사할 수 없습니다"))
