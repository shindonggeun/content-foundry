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
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tools.jackson.databind.json.JsonMapper
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import javax.imageio.ImageIO

class GoogleVideoAdapterTest {
    private val clock = Clock.fixed(Instant.EPOCH, ZoneOffset.UTC)
    private val ref = ProviderRequestRef("scene_1")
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
            val submitted = GoogleVideoAdapter(server, clock).submit(input)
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
    fun `resume by id and wait for file activation without another submit or download`() {
        FakeVideoServer().use { server ->
            server.reply("""{"id":"scene_1","status":"in_progress"}""")
            val submission = GoogleVideoAdapter(server, clock).submit(request())
            val resumed = GoogleVideoAdapter(server, clock)
            server.reply("""{"id":"scene_1","status":"in_progress"}""")
            assertEquals(VideoProgress.Generating, resumed.poll(submission.ref))
            server.reply("""{"id":"scene_1","status":"completed","output_video":{"uri":"files/clip-1"}}""")
            val pending = assertInstanceOf(VideoProgress.Processing::class.java, resumed.poll(submission.ref))
            assertEquals(ProviderStatus.ACCEPTED, pending.status)
            server.reply("""{"name":"files/clip-1","state":"PROCESSING"}""")
            assertEquals(pending, resumed.checkFile(pending))
            server.reply("""{"name":"files/clip-1","state":"ACTIVE","mimeType":"video/mp4"}""")
            val ready = assertInstanceOf(VideoProgress.Ready::class.java, resumed.checkFile(pending))
            assertEquals(ProviderStatus.SUCCEEDED, ready.status)
            assertEquals("files/clip-1", ready.file)
            assertEquals(
                listOf("POST /v1beta/interactions", "GET /v1beta/interactions/scene_1", "GET /v1beta/interactions/scene_1",
                    "GET /v1beta/files/clip-1", "GET /v1beta/files/clip-1"),
                server.calls,
            )
        }
    }

    @Test
    fun `only model output is eligible and failed or non MP4 files are not ready`() {
        FakeVideoServer().use { server ->
            val adapter = GoogleVideoAdapter(server, clock)
            server.reply(
                """{"id":"scene_1","status":"completed","steps":[
                {"type":"user_input","content":[{"type":"video","uri":"files/input"}]},
                {"type":"model_output","content":[{"type":"video","uri":"files/out"}]}]}""",
            )
            val pending = assertInstanceOf(VideoProgress.Processing::class.java, adapter.poll(ref))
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
            val adapter = GoogleVideoAdapter(server, clock)
            for ((code, expected) in mapOf("SAFETY" to VideoFailure.POLICY, "RESOURCE_EXHAUSTED" to VideoFailure.QUOTA)) {
                server.reply("""{"id":"scene_1","status":"failed","errors":[{"code":"$code","message":"canary"}]}""")
                val failure = assertInstanceOf(VideoProgress.Failed::class.java, adapter.poll(ref))
                assertEquals(expected, failure.reason)
                assertEquals(ProviderStatus.FAILED, failure.status)
            }
            assertEquals(emptyList<ByteArray>(), server.bodies)
        }
    }

    @Test
    fun `uncertain submission is not retried and definite rejection is distinct`() {
        FakeVideoServer().use { server ->
            val adapter = GoogleVideoAdapter(server, clock)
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
            val adapter = GoogleVideoAdapter(server, clock)
            assertThrows(IllegalArgumentException::class.java) { adapter.poll(ProviderRequestRef("../other")) }
            assertEquals(0, server.calls.size)
            server.reply("{}", 404)
            assertThrows(UnknownProviderRequestException::class.java) { adapter.poll(ref) }
            for (body in listOf(
                "canary",
                """{"id":"wrong","status":"in_progress"}""",
                """{"id":"scene_1","status":"completed"}""",
                """{"id":"scene_1","status":"new_state"}""",
                """{"id":"scene_1","status":"completed","output_video":{"uri":"https://canary.invalid/files/x"}}""",
            )) {
                server.reply(body)
                val failure = assertThrows(ProviderUnavailableException::class.java) { adapter.poll(ref) }
                assertFalse(failure.stackTraceToString().contains("canary"))
            }
            assertEquals(List(6) { "GET /v1beta/interactions/scene_1" }, server.calls)
        }
    }
}
