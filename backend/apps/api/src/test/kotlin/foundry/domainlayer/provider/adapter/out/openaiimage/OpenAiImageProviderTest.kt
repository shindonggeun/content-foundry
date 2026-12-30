package foundry.domainlayer.provider.adapter.out.openaiimage

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import foundry.domainlayer.provider.domain.model.Capability
import foundry.domainlayer.provider.domain.model.ImageInput
import foundry.domainlayer.provider.domain.model.ProviderRejectedException
import foundry.domainlayer.provider.domain.model.ProviderRequest
import foundry.domainlayer.provider.domain.model.ProviderResponseLostException
import foundry.domainlayer.provider.domain.model.ProviderStatus
import foundry.domainlayer.provider.domain.model.ResearchInput
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.provider.domain.model.UsageOutcome
import foundry.domainlayer.provider.domain.model.UsageUnit
import foundry.global.hash.sha256Hex
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.math.BigDecimal
import java.net.InetSocketAddress
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO

class OpenAiImageProviderTest {
    private val credential = "test-" + UUID.randomUUID()
    private val prompt = "해 질 무렵 \"작은 섬\"과 바다\n푸른 물결"
    private val image = ImageInput(prompt, 1024, 1536)
    private val ceiling = BigDecimal("0.123456789")
    private val calls = CopyOnWriteArrayList<String>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val mapper = JsonMapper.builder().build()

    private fun serve(handler: (HttpExchange) -> Unit) {
        server.createContext("/") { exchange ->
            exchange.use {
                calls += "${it.requestMethod} ${it.requestURI}"
                handler(it)
            }
        }
        server.start()
    }

    @AfterEach
    fun close() = server.stop(0)

    private fun HttpExchange.respond(status: Int, body: String) {
        val bytes = body.toByteArray()
        responseHeaders.set("Content-Type", "application/json")
        sendResponseHeaders(status, bytes.size.toLong())
        responseBody.write(bytes)
    }

    private fun provider(timeout: Duration = Duration.ofSeconds(5), quality: String = "medium") =
        OpenAiImageProvider(server.address.port, credential, "image-fixture", quality, ceiling, timeout)

    private fun request(key: String = "job:1") = ProviderRequest(key, image, Instant.now())

    @Test
    fun `prepare accepts only portrait images and a modified ceiling cannot be submitted`() {
        serve { it.respond(500, "{}") }
        val adapter = provider()
        assertEquals(setOf(Capability.IMAGE), adapter.capabilities())
        val invalid = listOf(
            ResearchInput(UUID.randomUUID(), 1, "질문"), image.copy(width = 1536, height = 1024),
            image.copy(width = 1024, height = 1024), image.copy(prompt = " "),
        )
        invalid.forEach { input ->
            assertThrows(IllegalArgumentException::class.java) { adapter.prepare(request().copy(input = input)) }
        }
        assertThrows(IllegalArgumentException::class.java) { provider(quality = "bad") }
        assertThrows(IllegalArgumentException::class.java) {
            OpenAiImageProvider(server.address.port, "invalid", "image-fixture", "low", ceiling)
        }
        val prepared = adapter.prepare(request())
        assertThrows(IllegalArgumentException::class.java) { adapter.submit(prepared.copy(estimatedMax = BigDecimal.ZERO)) }
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `only the image endpoint receives the portrait request and collection keeps costs unknown`() {
        val original = png()
        val body = mapper.writeValueAsString(
            mapOf(
                "data" to listOf(mapOf("b64_json" to Base64.getEncoder().encodeToString(original))),
                "usage" to mapOf("input_tokens" to 20, "output_tokens" to 50, "total_tokens" to 70),
            ),
        )
        val received = CopyOnWriteArrayList<String>()
        serve {
            if (it.requestHeaders.getFirst("Authorization") == "Bearer $credential" &&
                it.requestHeaders.getFirst("Content-Type").startsWith("application/json")
            ) received += it.requestBody.bufferedReader().readText()
            it.respond(200, body)
        }
        val adapter = provider()
        val prepared = adapter.prepare(request())
        assertEquals("OPENAI", prepared.provider)
        assertEquals(SourceMode.OFFICIAL_API, prepared.sourceMode)
        assertEquals(UsageUnit.USD, prepared.unit)
        assertEquals(ceiling, prepared.estimatedMax)
        val submitted = adapter.submit(prepared)
        val payload = mapper.readTree(received.single())
        assertEquals("image-fixture", payload["model"].asString())
        assertEquals("medium", payload["quality"].asString())
        assertEquals("1024x1536", payload["size"].asString())
        assertEquals("png", payload["output_format"].asString())
        assertEquals(1, payload["n"].asInt())
        assertTrue(payload["prompt"].asString().startsWith(prompt))
        assertTrue(payload["prompt"].asString().contains("No text"))
        assertFalse(received.single().contains(credential))
        assertEquals(image.inputHash, submitted.inputHash)
        assertEquals(submitted, adapter.find(prepared.requestKey))
        assertEquals(ProviderStatus.SUCCEEDED, adapter.poll(submitted.ref))
        val result = adapter.collect(submitted.ref)
        val artifact = result.artifacts.single()
        assertEquals("image/png", artifact.mediaType)
        assertArrayEquals(original, artifact.bytes)
        assertEquals(sha256Hex(original), artifact.sha256)
        artifact.bytes.fill(0)
        assertArrayEquals(original, adapter.collect(submitted.ref).artifacts.single().bytes)
        assertEquals(OpenAiImageTokenUsage(20, 50, 70), adapter.tokenUsage(submitted.ref))
        with(result.receipt) {
            assertEquals(prepared.requestKey, requestKey)
            assertEquals(prepared.provider, provider)
            assertEquals(Capability.IMAGE, capability)
            assertEquals(UsageUnit.USD, unit)
            assertEquals(ceiling, estimatedMax)
            assertEquals(UsageOutcome.UNKNOWN, outcome)
            assertNull(actual)
            assertNull(cashAmount)
            assertNull(currency)
        }
        assertThrows(OpenAiImageDuplicateSubmitException::class.java) { adapter.submit(prepared) }
        assertEquals(listOf("POST /v1/images/generations"), calls)
    }

    private fun png(width: Int = 1024, height: Int = 1536): ByteArray = ByteArrayOutputStream().use {
        ImageIO.write(BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), "png", it)
        it.toByteArray()
    }

    @Test
    fun `explicit rate limit carries retry delay but never replays the same key`() {
        serve {
            it.responseHeaders.set("Retry-After", "37")
            it.respond(429, """{"error":{"type":"requests","code":"rate_limit_exceeded"}}""")
        }
        val adapter = provider()
        for (key in listOf("job:1", "job:2")) {
            val prepared = adapter.prepare(request(key))
            val failure = assertThrows(ProviderRejectedException::class.java) { adapter.submit(prepared) }
            assertEquals(Duration.ofSeconds(37), failure.retryAfter)
            assertThrows(OpenAiImageDuplicateSubmitException::class.java) { adapter.submit(prepared) }
        }
        assertEquals(2, calls.size)
    }

    @Test
    fun `retry date is measured against the adapter clock`() {
        serve {
            it.responseHeaders.set("Retry-After", "Wed, 21 Oct 2015 07:28:00 GMT")
            it.respond(429, """{"error":{"type":"rate_limit_exceeded"}}""")
        }
        val clock = Clock.fixed(Instant.parse("2015-10-21T07:27:00Z"), ZoneOffset.UTC)
        val adapter = OpenAiImageProvider(server.address.port, credential, "image-fixture", "low", ceiling, clock = clock)
        val failure = assertThrows(ProviderRejectedException::class.java) {
            adapter.submit(adapter.prepare(request()))
        }
        assertEquals(Duration.ofMinutes(1), failure.retryAfter)
        assertEquals(1, calls.size)
    }

    @Test
    fun `credit exhaustion takes precedence over retry hints and blocks already prepared calls`() {
        serve {
            it.responseHeaders.set("Retry-After", "1")
            it.respond(429, """{"error":{"type":"insufficient_quota","code":"insufficient_quota","message":"$credential"}}""")
        }
        val adapter = provider()
        val first = adapter.prepare(request())
        val next = adapter.prepare(request("job:2"))
        val failure = assertThrows(OpenAiImageQuotaExhaustedException::class.java) { adapter.submit(first) }
        assertFalse(failure.stackTraceToString().contains(credential))
        assertThrows(OpenAiImageQuotaExhaustedException::class.java) { adapter.submit(next) }
        assertEquals(1, calls.size)
    }

    @Test
    fun `ambiguous and oversized 429 responses never grant retry permission`() {
        val bodies = listOf(
            """{"error":{"type":"unknown"}}""",
            """{"error":{"code":"rate_limit_exceeded","message":"${"x".repeat(65536)}"}}""",
        )
        serve { it.respond(429, bodies[calls.lastIndex]) }
        val adapter = provider()
        bodies.indices.forEach {
            val prepared = adapter.prepare(request("job:$it"))
            assertThrows(ProviderResponseLostException::class.java) { adapter.submit(prepared) }
            assertThrows(OpenAiImageDuplicateSubmitException::class.java) { adapter.submit(prepared) }
        }
        assertEquals(bodies.size, calls.size)
    }

    @Test
    fun `hard billing limit blocks the next generation`() {
        serve { it.respond(400, """{"error":{"code":"billing_hard_limit_reached"}}""") }
        val adapter = provider()
        repeat(2) {
            assertThrows(OpenAiImageQuotaExhaustedException::class.java) {
                adapter.submit(adapter.prepare(request("job:$it")))
            }
        }
        assertEquals(1, calls.size)
    }

    @Test
    fun `an authentication error is not a retryable refusal and does not expose provider text`() {
        serve { it.respond(401, """{"error":{"code":"invalid_api_key","message":"$credential"}}""") }
        val adapter = provider()
        val failure = assertThrows(OpenAiImagePermanentRefusalException::class.java) {
            adapter.submit(adapter.prepare(request()))
        }
        assertFalse(failure.stackTraceToString().contains(credential))
        assertEquals(1, calls.size)
    }

    @Test
    fun `an ambiguous server response cannot be resubmitted even under concurrent callers`() {
        serve { it.respond(503, """{"error":{"message":"$credential"}}""") }
        val adapter = provider()
        val prepared = adapter.prepare(request())
        val failures = Executors.newFixedThreadPool(4).use { pool ->
            pool.invokeAll(List(4) { Callable { runCatching { adapter.submit(prepared) }.exceptionOrNull() } })
                .map { it.get() }
        }
        assertEquals(1, failures.count { it is ProviderResponseLostException })
        assertEquals(3, failures.count { it is OpenAiImageDuplicateSubmitException })
        assertNull(adapter.find(prepared.requestKey))
        assertEquals(1, calls.size)
    }

    @Test
    fun `redirect is not followed and image URLs are never fetched`() {
        val localUrl = "http://127.0.0.1:${server.address.port}/unexpected"
        serve {
            if (calls.size == 1) {
                it.responseHeaders.set("Location", localUrl)
                it.respond(307, "{}")
            } else {
                it.respond(200, """{"data":[{"url":"$localUrl"}]}""")
            }
        }
        val adapter = provider()
        repeat(2) {
            assertThrows(ProviderResponseLostException::class.java) { adapter.submit(adapter.prepare(request("job:$it"))) }
        }
        assertEquals(List(2) { "POST /v1/images/generations" }, calls)
    }

    @Test
    fun `invalid image data cannot become an artifact or leak into an exception`() {
        val wrongSize = Base64.getEncoder().encodeToString(png(1, 1))
        val corrupt = png().also { it[it.lastIndex] = it.last().inc() }
        val bodies = listOf(
            """{"data":[{"b64_json":"${Base64.getEncoder().encodeToString(corrupt)}"}]}""",
            """{"data":[{"b64_json":"$wrongSize"}]}""",
            """{"data":[{"b64_json":"not-base64:$credential"}]}""",
            """{"data":[]}""",
            """{"data":[{"b64_json":"YWJj"}]}""",
            """{"message":"$credential""",
        )
        serve { it.respond(200, bodies[calls.lastIndex]) }
        val adapter = provider()
        bodies.indices.forEach {
            val prepared = adapter.prepare(request("job:$it"))
            val failure = assertThrows(ProviderResponseLostException::class.java) { adapter.submit(prepared) }
            assertFalse(failure.stackTraceToString().contains(credential))
            assertFalse(failure.stackTraceToString().contains(prompt))
            assertNull(adapter.find(prepared.requestKey))
        }
        assertEquals(bodies.size, calls.size)
    }

    @Test
    fun `connection closed after reading the request does not trigger a second post`() {
        serve { it.requestBody.readAllBytes() }
        val adapter = provider()
        val prepared = adapter.prepare(request())
        assertThrows(ProviderResponseLostException::class.java) { adapter.submit(prepared) }
        assertNull(adapter.find(prepared.requestKey))
        assertThrows(OpenAiImageDuplicateSubmitException::class.java) { adapter.submit(prepared) }
        assertEquals(1, calls.size)
    }

    @Test
    fun `a stalled body times out after headers without retry`() {
        val release = CountDownLatch(1)
        serve {
            it.sendResponseHeaders(200, 64)
            it.responseBody.write(123)
            it.responseBody.flush()
            release.await(6, TimeUnit.SECONDS)
        }
        try {
            val adapter = provider(Duration.ofSeconds(1))
            val prepared = adapter.prepare(request())
            val start = System.nanoTime()
            assertThrows(ProviderResponseLostException::class.java) { adapter.submit(prepared) }
            assertTrue(Duration.ofNanos(System.nanoTime() - start) < Duration.ofSeconds(5))
            assertNull(adapter.find(prepared.requestKey))
            assertEquals(1, calls.size)
        } finally {
            release.countDown()
        }
    }
}
