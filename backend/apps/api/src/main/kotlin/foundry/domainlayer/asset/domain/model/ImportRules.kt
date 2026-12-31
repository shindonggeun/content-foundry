package foundry.domainlayer.asset.domain.model

import foundry.global.error.UnprocessableRequestException

private const val MIB = 1024L * 1024

/**
 * 외부에서 만든 파일로 받는 형식. SVG 는 스크립트를 담을 수 있어 받지 않는다(ADR-033).
 * [matches] 는 파일의 첫 [ImportRules.HEAD_BYTES] 바이트를 본다.
 */
enum class ImportFormat(
    val kind: AssetKind,
    val mediaType: String,
    val extension: String,
    val matches: (ByteArray) -> Boolean,
) {
    PNG(AssetKind.IMAGE, "image/png", "png", { it.has(0, "\u0089PNG\r\n\u001a\n") }),
    JPEG(AssetKind.IMAGE, "image/jpeg", "jpg", { it.has(0, "\u00ff\u00d8\u00ff") }),
    WEBP(AssetKind.IMAGE, "image/webp", "webp", { it.has(0, "RIFF") && it.has(8, "WEBP") }),
    MP4(AssetKind.VIDEO, "video/mp4", "mp4", { it.has(4, "ftyp") }),
    WAV(AssetKind.AUDIO, "audio/wav", "wav", { it.has(0, "RIFF") && it.has(8, "WAVE") }),
    MP3(AssetKind.AUDIO, "audio/mpeg", "mp3", { it.has(0, "ID3") || it.startsWithMp3Frame() }),
    M4A(AssetKind.AUDIO, "audio/mp4", "m4a", { it.has(4, "ftyp") }),
    JSON(AssetKind.CAPTION, "application/json", "json", { it.firstText() in setOf('{', '[') }),
    SRT(AssetKind.CAPTION, "application/x-subrip", "srt", { it.firstText() in '0'..'9' }),
    VTT(AssetKind.CAPTION, "text/vtt", "vtt", { it.has(0, "WEBVTT") || it.has(0, "${BOM}WEBVTT") }),
}

object ImportRules {
    const val HEAD_BYTES = 16

    private val maxBytes = mapOf(
        AssetKind.VIDEO to 512 * MIB,
        AssetKind.AUDIO to 64 * MIB,
        AssetKind.IMAGE to 20 * MIB,
        AssetKind.CAPTION to 1 * MIB,
    )

    fun maxBytes(kind: AssetKind): Long = maxBytes.getValue(kind)

    /** @throws UnprocessableRequestException 받지 않는 형식이거나, 너무 크거나, 길이가 맞지 않게 적혔다 */
    fun check(kind: AssetKind, mediaType: String, sizeBytes: Long, durationMs: Int?): ImportFormat {
        val format = ImportFormat.entries.find { it.kind == kind && it.mediaType == mediaType }
        val limit = maxBytes(kind)
        val timed = kind == AssetKind.VIDEO || kind == AssetKind.AUDIO
        val reasons = buildMap {
            if (format == null) put("mediaType", "$kind 로 받지 않는 형식입니다")
            if (sizeBytes > limit) put("sizeBytes", "$kind 는 ${limit}바이트까지입니다")
            if (timed && durationMs == null) put("durationMs", "영상과 음성은 길이가 필요합니다")
            if (!timed && durationMs != null) put("durationMs", "영상과 음성에만 적습니다")
        }
        if (format == null || reasons.isNotEmpty()) throw UnprocessableRequestException(reasons)
        return format
    }

    /** 접수할 때 [check] 를 통과한 형식만 넘긴다. */
    fun formatOf(mediaType: String): ImportFormat = ImportFormat.entries.first { it.mediaType == mediaType }
}

/** UTF-8 BOM 을 한 바이트씩 적은 것. 자막 편집기가 붙이기도 한다. */
private const val BOM = "\u00ef\u00bb\u00bf"

private fun ByteArray.has(offset: Int, text: String): Boolean {
    val expected = text.toByteArray(Charsets.ISO_8859_1)
    return size >= offset + expected.size && expected.indices.all { this[offset + it] == expected[it] }
}

/** MPEG Layer III 프레임의 동기 비트. AAC(ADTS)는 layer 비트가 달라 걸러진다. */
private fun ByteArray.startsWithMp3Frame(): Boolean =
    size >= 2 && this[0].toInt() and 0xff == 0xff && this[1].toInt() and 0xe6 == 0xe2

/** BOM 과 공백 뒤의 첫 글자. */
private fun ByteArray.firstText(): Char? =
    toString(Charsets.ISO_8859_1).removePrefix(BOM).firstOrNull { it !in " \t\r\n" }
