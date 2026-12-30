package foundry.domainlayer.provider.adapter.out.googlevideo

import foundry.domainlayer.provider.domain.model.ProviderRejectedException
import foundry.domainlayer.provider.domain.model.ProviderRequestRef
import foundry.domainlayer.provider.domain.model.ProviderResponseLostException
import foundry.domainlayer.provider.domain.model.ProviderStatus
import foundry.domainlayer.provider.domain.model.ProviderUnavailableException
import foundry.domainlayer.provider.domain.model.UnknownProviderRequestException
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tools.jackson.databind.json.JsonMapper
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO

class GoogleVideoAdapterTest {
    private companion object {
        private const val IMAGE = "mwader/static-ffmpeg@sha256:11a44711684c0b9f754c047dcd64235b8b52deab251bd0e0a86f22faa160749c"
        private var ffmpeg = "ffmpeg"
        private var ffprobe = "ffprobe"

        // CI 러너에는 영상 도구가 없다. 고정한 7.1.1 이미지에서 두 실행 파일만 복사하고 컨테이너는 시작하지 않는다.
        @JvmStatic
        @BeforeAll
        fun prepareTools(@TempDir tools: Path) {
            if (System.getenv("CI") != "true") return
            fun docker(vararg args: String) {
                val process = ProcessBuilder("docker", *args).inheritIO().start()
                try {
                    check(process.waitFor(120, TimeUnit.SECONDS) && process.exitValue() == 0)
                } finally {
                    if (process.isAlive) process.destroyForcibly()
                }
            }
            val container = tools.resolve("container")
            docker("create", "--network", "none", "--cidfile", container.toString(), IMAGE, "-version")
            val id = Files.readString(container).trim()
            try {
                ffmpeg = tools.resolve("ffmpeg").toString()
                ffprobe = tools.resolve("ffprobe").toString()
                docker("cp", "$id:/ffmpeg", ffmpeg)
                docker("cp", "$id:/ffprobe", ffprobe)
            } finally {
                docker("rm", id)
            }
        }
    }

    private val clock = Clock.fixed(Instant.EPOCH, ZoneOffset.UTC)
    private val ref = ProviderRequestRef("scene_1")
    private fun receipt(id: ProviderRequestRef = ref, ms: Int = 5000) =
        VideoReceipt(foundry.domainlayer.provider.domain.model.Submission(id, "local-1", request(ms).inputHash, clock.instant()), ms)

    @TempDir
    lateinit var directory: Path

    private fun clip(size: String = "720x1280", seconds: Int = 3, sar: String = "1", format: String = "mp4"): ByteArray {
        val path = directory.resolve("sample.$format")
        val generator = ProcessBuilder(
            ffmpeg, "-nostdin", "-v", "error", "-y", "-f", "lavfi", "-i", "color=s=$size:r=5:d=$seconds",
            "-vf", "setsar=$sar", "-threads", "1", "-c:v", "libx264", "-preset", "ultrafast",
            "-movflags", "+faststart", path.toString(),
        ).start()
        try {
            check(generator.waitFor(20, TimeUnit.SECONDS) && generator.exitValue() == 0)
            return Files.readAllBytes(path)
        } finally {
            if (generator.isAlive) generator.destroyForcibly()
        }
    }

    private val image = ByteArrayOutputStream().also {
        ImageIO.write(BufferedImage(9, 16, BufferedImage.TYPE_INT_RGB), "png", it)
    }.toByteArray()

    private fun request(
        ms: Int = 5000,
        ratio: String = "9:16",
        resolution: String = "720p",
        bytes: ByteArray = image,
        mime: String = "image/png",
    ) = VideoSubmission("local-1", "A boat on a lake", bytes, mime, ms, ratio, resolution)

    @Test
    fun `invalid inputs are not rounded cropped or submitted`() {
        for (ms in listOf(0, 2999, 3500, 15001, 16000)) {
            assertThrows(IllegalArgumentException::class.java) { request(ms) }
        }
        assertThrows(IllegalArgumentException::class.java) { request(ratio = "16:9") }
        assertThrows(IllegalArgumentException::class.java) { request(resolution = "1080p") }
        assertThrows(IllegalArgumentException::class.java) { request(bytes = byteArrayOf()) }
        assertThrows(IllegalArgumentException::class.java) { request(mime = "video/mp4") }
        assertNotEquals(request(3000).inputHash, request(4000).inputHash)
    }

    @ParameterizedTest
    @ValueSource(ints = [3, 8, 15])
    fun `submits a snapshot of the image and exact video settings`(seconds: Int) {
        FakeVideoServer().use { server ->
            val original = image.copyOf()
            val input = request(seconds * 1000, bytes = original)
            original.fill(0)
            server.reply("""{"id":"scene_1","status":"in_progress"}""")
            val submitted = GoogleVideoAdapter(server, clock, ffprobe).submit(input).submission
            assertEquals(ref, submitted.ref)
            assertEquals(input.inputHash, submitted.inputHash)
            assertEquals(clock.instant(), submitted.submittedAt)
            assertEquals(listOf("POST /v1beta/interactions"), server.calls)
            val json = JsonMapper.builder().build().readTree(server.bodies.single())
            assertEquals("gemini-omni-1.2-flash", json["model"].asString())
            assertEquals(true, json["background"].asBoolean())
            assertEquals(true, json["store"].asBoolean())
            assertEquals("image", json.at("/input/0/type").asString())
            assertEquals("image/png", json.at("/input/0/mime_type").asString())
            assertArrayEquals(image, Base64.getDecoder().decode(json.at("/input/0/data").asString()))
            assertEquals("A boat on a lake", json.at("/input/1/text").asString())
            val format = json["response_format"]
            assertEquals(listOf("video", "uri", "9:16", "720p", "${seconds}s"),
                listOf("type", "delivery", "aspect_ratio", "resolution", "duration").map { format[it].asString() })
        }
    }

    @Test
    fun `resume by id and wait for file activation and download only after activation`() {
        FakeVideoServer().use { server ->
            server.reply("""{"id":"scene_1","status":"in_progress"}""")
            val submission = GoogleVideoAdapter(server, clock, ffprobe).submit(request(3000))
            val resumed = GoogleVideoAdapter(server, clock, ffprobe)
            server.reply("""{"id":"scene_1","status":"in_progress"}""")
            assertEquals(VideoProgress.Generating, resumed.poll(submission))
            server.reply("""{"id":"scene_1","status":"completed","output_video":{"uri":"files/clip-1"}}""")
            val pending = assertInstanceOf(VideoProgress.Processing::class.java, resumed.poll(submission))
            assertEquals(ProviderStatus.ACCEPTED, pending.status)
            server.reply("""{"name":"files/clip-1","state":"PROCESSING"}""")
            assertEquals(pending, resumed.checkFile(pending))
            server.reply("""{"name":"files/clip-1","state":"ACTIVE","mimeType":"video/mp4"}""")
            val expected = clip()
            server.video(expected)
            val ready = assertInstanceOf(VideoProgress.Ready::class.java, resumed.checkFile(pending))
            assertEquals(ProviderStatus.SUCCEEDED, ready.status)
            assertEquals("files/clip-1", ready.file)
            ready.bytes().fill(0)
            assertArrayEquals(expected, ready.bytes())
            assertEquals(
                listOf("POST /v1beta/interactions", "GET /v1beta/interactions/scene_1", "GET /v1beta/interactions/scene_1",
                    "GET /v1beta/files/clip-1", "GET /v1beta/files/clip-1",
                    "GET /download/v1beta/files/clip-1:download?alt=media"),
                server.calls,
            )
        }
    }

    @Test
    fun `only model output is eligible and failed or non MP4 files are not ready`() {
        FakeVideoServer().use { server ->
            val adapter = GoogleVideoAdapter(server, clock, ffprobe)
            server.reply(
                """{"id":"scene_1","status":"completed","steps":[
                {"type":"user_input","content":[{"type":"video","uri":"files/input"}]},
                {"type":"model_output","content":[{"type":"video","uri":"files/out"}]}]}""",
            )
            val pending = assertInstanceOf(VideoProgress.Processing::class.java, adapter.poll(receipt()))
            assertEquals("files/out", pending.file)
            for (state in listOf("FAILED", "ACTIVE")) {
                server.reply("""{"name":"files/out","state":"$state","mimeType":"text/html"}""")
                assertEquals(ProviderStatus.FAILED, adapter.checkFile(pending).status)
            }
            server.reply("""{"name":"files/wrong","state":"ACTIVE","mimeType":"video/mp4"}""")
            assertThrows(ProviderUnavailableException::class.java) { adapter.checkFile(pending) }
        }
    }

    @Test
    fun `policy and quota failures stop without changing the prompt or retrying`() {
        FakeVideoServer().use { server ->
            val adapter = GoogleVideoAdapter(server, clock, ffprobe)
            for ((code, expected) in mapOf("SAFETY" to VideoFailure.POLICY, "RESOURCE_EXHAUSTED" to VideoFailure.QUOTA)) {
                server.reply("""{"id":"scene_1","status":"failed","errors":[{"code":"$code","message":"canary"}]}""")
                val failure = assertInstanceOf(VideoProgress.Failed::class.java, adapter.poll(receipt()))
                assertEquals(expected, failure.reason)
                assertEquals(ProviderStatus.FAILED, failure.status)
            }
            assertEquals(emptyList<ByteArray>(), server.bodies)
        }
    }

    @Test
    fun `uncertain submission is not retried and definite rejection is distinct`() {
        FakeVideoServer().use { server ->
            val adapter = GoogleVideoAdapter(server, clock, ffprobe)
            for (status in listOf(0, 503, 200, 429)) {
                if (status != 0) server.reply("""{"id":"../canary?x"}""", status)
                val input = request()
                val error = if (status == 429) ProviderRejectedException::class.java else ProviderResponseLostException::class.java
                val failure = assertThrows(error) { adapter.submit(input) }
                assertFalse(failure.toString().contains("canary"))
                assertThrows(IllegalStateException::class.java) { adapter.submit(input) }
            }
            assertEquals(4, server.calls.size)
        }
    }

    @Test
    fun `bad references and unknown responses never become a download target`() {
        FakeVideoServer().use { server ->
            val adapter = GoogleVideoAdapter(server, clock, ffprobe)
            assertThrows(IllegalArgumentException::class.java) { adapter.poll(receipt(ProviderRequestRef("../other"))) }
            assertEquals(0, server.calls.size)
            server.reply("{}", 404)
            assertThrows(UnknownProviderRequestException::class.java) { adapter.poll(receipt()) }
            for (body in listOf(
                "canary",
                """{"id":"wrong","status":"in_progress"}""",
                """{"id":"scene_1","status":"completed"}""",
                """{"id":"scene_1","status":"new_state"}""",
                """{"id":"scene_1","status":"completed","output_video":{"uri":"https://canary.invalid/files/x"}}""",
            )) {
                server.reply(body)
                val failure = assertThrows(ProviderUnavailableException::class.java) { adapter.poll(receipt()) }
                assertFalse(failure.stackTraceToString().contains("canary"))
            }
            assertEquals(List(6) { "GET /v1beta/interactions/scene_1" }, server.calls)
        }
    }

    @Test
    fun `active MP4 metadata cannot make malformed or mismatched bytes ready`() {
        FakeVideoServer().use { server ->
            val adapter = GoogleVideoAdapter(server, clock, ffprobe)
            val pending = VideoProgress.Processing("files/clip", receipt(ms = 3000))
            val original = clip()
            for ((reason, bytes) in listOf(
                "empty" to byteArrayOf(),
                "false MIME" to image,
                "QuickTime" to clip(format = "mov"),
                "truncated media after faststart header" to original.copyOf(original.size - 100),
                "damaged payload" to original.copyOf().apply { fill(0, size - 300) },
                "landscape" to clip("1280x720"),
                "non-square pixels" to clip(sar = "2"),
                "lower resolution" to clip("360x640"),
                "wrong duration" to clip(seconds = 4),
            )) {
                server.reply("""{"name":"files/clip","state":"ACTIVE","mimeType":"video/mp4"}""")
                server.video(bytes)
                val failure = assertInstanceOf(VideoProgress.Failed::class.java, adapter.checkFile(pending), reason)
                assertEquals(VideoFailure.FILE, failure.reason, reason)
            }
            assertEquals(0, server.bodies.size)
        }
    }

    @Test
    fun `download failure is not a successful file or another submission`() {
        FakeVideoServer().use { server ->
            val adapter = GoogleVideoAdapter(server, clock, ffprobe)
            val pending = VideoProgress.Processing("files/clip", receipt())
            for (status in listOf(302, 404, 503, 206)) {
                server.reply("""{"name":"files/clip","state":"ACTIVE","mimeType":"video/mp4"}""")
                server.reply("canary", status)
                val error = assertThrows(ProviderUnavailableException::class.java) { adapter.checkFile(pending) }
                assertFalse(error.stackTraceToString().contains("canary"))
            }
            assertEquals(0, server.bodies.size)
        }
    }
}
