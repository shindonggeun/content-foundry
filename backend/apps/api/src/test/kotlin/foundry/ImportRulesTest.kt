package foundry

import foundry.application.asset.AssetKind
import foundry.application.asset.COMPLETE_TIMEOUT
import foundry.application.asset.ImportFormat
import foundry.application.asset.ImportRules
import foundry.application.asset.PURGE_GRACE
import foundry.application.asset.UPLOAD_TIMEOUT
import foundry.application.storage.FinalKey
import foundry.application.storage.TempKey
import foundry.global.error.UnprocessableRequestException
import foundry.support.Contracts
import foundry.support.sha256
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import java.util.UUID

class ImportRulesTest {
    /** 앞부분만 있는 파일. 값은 16진수다. */
    private val samples = mapOf(
        ImportFormat.PNG to listOf("89504e470d0a1a0a0000000d49484452"),
        ImportFormat.JPEG to listOf("ffd8ffe000104a464946000101000001", "ffd8ffe1"),
        ImportFormat.WEBP to listOf("524946462400000057454250565038"),
        ImportFormat.MP4 to listOf("000000206674797069736f6d00000200"),
        ImportFormat.M4A to listOf("00000020667479704d34412000000200"),
        ImportFormat.WAV to listOf("524946462400000057415645666d7420"),
        ImportFormat.MP3 to listOf("49443304000000000023545353450000", "fffb9064000000000000000000000000", "fff3"),
        ImportFormat.JSON to listOf(hex("""[{"text":"안녕"}]"""), hex("\n {\"a\":1}")),
        ImportFormat.SRT to listOf(hex("1\r\n00:00:00,000 -"), hex("\uFEFF1\n00:00:00,000"), hex("\n1\n00:00:00,00")),
        ImportFormat.VTT to listOf(hex("WEBVTT\n\n00:00.0"), hex("\uFEFFWEBVTT\n\n00")),
    )

    @ParameterizedTest
    @EnumSource(ImportFormat::class)
    fun `each format accepts only its own files`(format: ImportFormat) {
        samples.getValue(format).forEach { assertTrue(format.matches(bytes(it)), it) }
        // MP4 와 M4A 는 같은 컨테이너다
        val same = setOf(format) + if (format in MP4_FAMILY) MP4_FAMILY else emptySet()
        (samples - same).forEach { (other, heads) ->
            heads.forEach { assertFalse(format.matches(bytes(it)), "$other $it") }
        }
    }

    @ParameterizedTest
    @EnumSource(ImportFormat::class)
    fun `web pages, vector images and unrelated files are refused as any format`(format: ImportFormat) {
        // 마지막은 AAC(ADTS)
        val heads = listOf("<!DOCTYPE html><", "<html><script>al", "<svg xmlns=\"http", "GIF89a", "x").map(::hex) +
            listOf("", "00", "fff15080", "4d5a9000")
        heads.forEach { assertFalse(format.matches(bytes(it)), it) }
    }

    /** `contracts/asset-ref.schema.json` 의 규칙이 정본이다. SVG 만 계약에 있고 가져올 수 없다. */
    @Test
    fun `formats and final keys follow the asset reference contract`() {
        val schema = Contracts.schema("asset-ref.schema.json")
        val (channel, asset) = List(2) { UUID.randomUUID() }
        val candidates = ImportFormat.entries.map { it.mediaType to it.extension } + ("image/svg+xml" to "svg")
        val allowed = AssetKind.entries.flatMap { kind ->
            candidates.filter { (mediaType, extension) ->
                val reference = mapOf(
                    "schemaVersion" to 1, "assetId" to "$asset", "channelId" to "$channel", "kind" to kind.name,
                    "objectKey" to FinalKey(channel, asset, extension).value, "sha256" to sha256(ByteArray(0)),
                    "sizeBytes" to 1, "mediaType" to mediaType, "durationMs" to 1, "sourceMode" to "MANUAL_IMPORT",
                    "rightsStatus" to "REVIEW_REQUIRED",
                )
                Contracts.violations(schema, Contracts.json.valueToTree(reference)).isEmpty()
            }.map { kind to it.first }
        }
        assertEquals(allowed - (AssetKind.IMAGE to "image/svg+xml"), ImportFormat.entries.map { it.kind to it.mediaType })
    }

    @ParameterizedTest
    @CsvSource(
        "VIDEO, video/mp4, 536870912, 1, ''",
        "AUDIO, audio/mpeg, 67108864, 1, ''",
        "IMAGE, image/png, 20971520, , ''",
        "CAPTION, text/vtt, 1048576, , ''",
        "VIDEO, video/mp4, 536870913, 1, sizeBytes",
        "AUDIO, audio/mpeg, 67108865, 1, sizeBytes",
        "IMAGE, image/png, 20971521, , sizeBytes",
        "CAPTION, text/vtt, 1048577, , sizeBytes",
        "VIDEO, video/mp4, 1, , durationMs",
        "AUDIO, audio/wav, 1, , durationMs",
        "IMAGE, image/png, 1, 1, durationMs",
        "CAPTION, text/vtt, 1, 1, durationMs",
        "IMAGE, image/svg+xml, 1, , mediaType",
        "IMAGE, video/mp4, 1, , mediaType",
        "VIDEO, video/webm, 536870913, , 'mediaType,sizeBytes,durationMs'",
    )
    fun `size and duration limits depend on the kind`(kind: AssetKind, type: String, size: Long, duration: Int?, wrong: String) {
        if (wrong.isEmpty()) {
            assertEquals(type, ImportRules.check(kind, type, size, duration).mediaType)
            return
        }
        val failure = assertThrows(UnprocessableRequestException::class.java) { ImportRules.check(kind, type, size, duration) }
        assertEquals(wrong.split(",").toSet(), failure.reasons.keys)
    }

    @Test
    fun `final and temporary keys cannot be swapped`() {
        val final = FinalKey(UUID.randomUUID(), UUID.randomUUID(), "png")
        assertThrows(IllegalArgumentException::class.java) { TempKey(final.value) }
        assertThrows(IllegalArgumentException::class.java) { FinalKey(TempKey.next(UUID.randomUUID(), UUID.randomUUID()).value) }
        assertEquals("png", final.extension)
    }

    /** 이보다 짧으면 진행 중인 요청의 임시 파일을 지울 수 있다. */
    @Test
    fun `purge waits longer than any transfer`() {
        assertTrue(PURGE_GRACE > UPLOAD_TIMEOUT && PURGE_GRACE > COMPLETE_TIMEOUT)
    }

    private fun hex(text: String) = text.toByteArray().toHexString()

    private fun bytes(hex: String) = hex.hexToByteArray().let { it.copyOf(minOf(it.size, ImportRules.HEAD_BYTES)) }

    private companion object {
        val MP4_FAMILY = setOf(ImportFormat.MP4, ImportFormat.M4A)
    }
}
