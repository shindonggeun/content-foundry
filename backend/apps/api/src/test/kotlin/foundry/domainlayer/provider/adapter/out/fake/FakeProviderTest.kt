package foundry.domainlayer.provider.adapter.out.fake

import com.fasterxml.jackson.annotation.JsonFormat
import foundry.domainlayer.provider.adapter.out.fake.FakeProvider.Scenario
import foundry.domainlayer.provider.domain.model.Artifact
import foundry.domainlayer.provider.domain.model.Capability
import foundry.domainlayer.provider.domain.model.ImageInput
import foundry.domainlayer.provider.domain.model.ProviderInput
import foundry.domainlayer.provider.domain.model.ProviderRejectedException
import foundry.domainlayer.provider.domain.model.ProviderRequest
import foundry.domainlayer.provider.domain.model.ProviderRequestRef
import foundry.domainlayer.provider.domain.model.ProviderResponseLostException
import foundry.domainlayer.provider.domain.model.ProviderResult
import foundry.domainlayer.provider.domain.model.ProviderStatus
import foundry.domainlayer.provider.domain.model.ResearchInput
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.provider.domain.model.SpeechInput
import foundry.domainlayer.provider.domain.model.UnknownProviderRequestException
import foundry.domainlayer.provider.domain.model.UsageReceipt
import foundry.domainlayer.provider.domain.model.UsageUnit
import foundry.domainlayer.provider.domain.model.VideoInput
import foundry.domainlayer.speech.adapter.out.fake.FakeSpeech
import foundry.support.Contracts
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import java.io.ByteArrayInputStream
import java.math.BigDecimal
import java.nio.ByteBuffer
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import javax.imageio.ImageIO

class FakeProviderTest {
    private val research = ResearchInput(
        UUID.fromString("00000000-0000-4000-8000-000000000002"), 1, "해저 케이블은 \"어떻게\" 고치나?",
    )
    private val image = ImageInput("바다 밑 케이블", 1080, 1920)
    private val speech = SpeechInput("fake-ko", "두 초")
    private val video = VideoInput("케이블이 흔들린다", Artifact("image/png", byteArrayOf(1, 2)), 720, 1280, 6_200)

    @Test
    fun `two instances return the same result`() {
        listOf(research, image, video, speech).forEach { input ->
            val (first, second) = List(2) { FakeProvider().run(request(input)) }
            assertEquals(first.receipt, second.receipt)
            assertEquals(first.artifacts.map { it.sha256 }, second.artifacts.map { it.sha256 })
            assertArrayEquals(first.artifacts.single().bytes, second.artifacts.single().bytes)
        }
        assertNotEquals(
            FakeProvider().run(request(image)).artifacts.single().sha256,
            FakeProvider().run(request(image, key = "request-2")).artifacts.single().sha256,
        )
    }

    @Test
    fun `research output is an unverified claim pack`() {
        val pack = Contracts.json.readTree(FakeProvider().run(request(research)).artifacts.single().bytes)
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.schema("claim-pack.schema.json"), pack))
        assertEquals(research.topicId.toString(), pack["topicId"].asString())
        val claim = pack["claims"].values().single()
        assertEquals("UNVERIFIED", claim["verificationStatus"].asString())
        assertEquals(0, claim["evidence"].size(), "없는 출처를 지어내지 않는다")
    }

    @Test
    fun `speech is silence as long as the timing preview and uses its characters`() {
        for (text in listOf("두 초", "줄\n바꿈 😀")) {
            val result = FakeProvider().run(request(speech.copy(spokenText = text)))
            assertEquals("audio/wav", result.artifacts.single().mediaType)
            assertArrayEquals(FakeSpeech().generateWav(text), result.artifacts.single().bytes)
            val characters = BigDecimal(text.codePointCount(0, text.length))
            assertEquals(
                Triple(UsageUnit.CHARACTERS, characters, characters),
                result.receipt.let { Triple(it.unit, it.estimatedMax, it.actual) },
            )
        }
        val refused = listOf(
            speech.copy(voiceId = "chirp3-hd-kore"), speech.copy(spokenText = ""), speech.copy(spokenText = "가".repeat(1001)),
            speech.copy(spokenText = "?!… 😀"), speech.copy(spokenText = "가\u0000"),
        )
        refused.forEach { assertThrows(IllegalArgumentException::class.java) { FakeProvider().prepare(request(it)) } }
    }

    @Test
    fun `an image is a png of the requested size`() {
        val artifact = FakeProvider().run(request(image)).artifacts.single()
        assertEquals("image/png", artifact.mediaType)
        assertEquals(1080 to 1920, ImageIO.read(ByteArrayInputStream(artifact.bytes)).let { it.width to it.height })
        val refused = listOf(image.copy(width = 0), image.copy(height = 4_097))
        refused.forEach { assertThrows(IllegalArgumentException::class.java) { FakeProvider().prepare(request(it)) } }
    }

    /** 파일이 15초이므로 그보다 긴 장면은 받지 않는다. 적은 길이가 파일과 다르면 렌더가 거절한다. */
    @Test
    fun `a video is a distinct silent clip charged by the second`() {
        val (first, second) = listOf("request-1", "request-2").map { FakeProvider().run(request(video, key = it)) }
        val clip = first.artifacts.single()
        assertEquals("video/mp4" to 15_000, clip.mediaType to clip.durationMs)
        assertEquals("ftyp", clip.bytes.decodeToString(4, 8))
        // mvhd 버전 0 은 이름, 버전, 만든 시각, 고친 시각 다음에 timescale 과 길이를 둔다
        val header = ByteBuffer.wrap(clip.bytes, String(clip.bytes, Charsets.ISO_8859_1).indexOf("mvhd") + 16, 8)
        val (timescale, length) = header.getInt() to header.getInt()
        assertEquals(clip.durationMs, length * 1_000 / timescale)
        assertNotEquals(clip.sha256, second.artifacts.single().sha256)
        assertEquals(
            Triple(UsageUnit.SECONDS, BigDecimal(7), BigDecimal(7)),
            first.receipt.let { Triple(it.unit, it.estimatedMax, it.actual) },
        )
        val refused = listOf(video.copy(durationMs = 15_001), video.copy(durationMs = 0), video.copy(width = 1080, height = 1920))
        refused.forEach { assertThrows(IllegalArgumentException::class.java) { FakeProvider().prepare(request(it)) } }
        assertEquals(BigDecimal(15), FakeProvider().prepare(request(video.copy(durationMs = 15_000))).estimatedMax)
    }

    @Test
    fun `receipts match the contract and never cost cash`() {
        val schema = Contracts.schema("usage-receipt.schema.json")
        listOf(Scenario.SUCCEED, Scenario.FAIL).forEach { scenario ->
            listOf(research, image, video, speech).forEach { input ->
                val receipt = FakeProvider(scenario).run(request(input)).receipt.toWire()
                assertEquals(emptySet<String>(), Contracts.violations(schema, receipt))
                assertEquals("MOCK", receipt["sourceMode"].asString())
                assertEquals("0", receipt["cashAmount"].asString())
            }
        }
    }

    @Test
    fun `prepare has no side effect and ignores the request time`() {
        val provider = FakeProvider()
        val prepared = provider.prepare(request(research))
        assertNull(provider.find(prepared.requestKey))
        assertEquals(0, provider.submitCount(prepared.requestKey))
        val later = request(research).copy(requestedAt = Instant.parse("2027-01-01T00:00:00Z"))
        assertEquals(prepared.inputHash, provider.prepare(later).inputHash)
        assertNotEquals(prepared.inputHash, provider.prepare(request(research.copy(researchRevision = 2))).inputHash)
        assertEquals(setOf(Capability.RESEARCH, Capability.IMAGE, Capability.VIDEO, Capability.SPEECH), provider.capabilities())
        assertEquals(
            Triple("FAKE", SourceMode.MOCK, "other"),
            FakeProvider(model = "other").prepare(request(image)).let { Triple(it.provider, it.sourceMode, it.model) },
        )
    }

    /** 참조는 DB 와 로그에 남는다. 거절한 값은 예외에도 남기지 않는다. */
    @Test
    fun `a request reference is visible ascii`() {
        listOf("", "secret value", "secret\n", "비밀", "s".repeat(201)).forEach { value ->
            val refused = assertThrows(IllegalArgumentException::class.java) { ProviderRequestRef(value) }
            assertTrue(value.isEmpty() || value !in refused.message.orEmpty(), refused.message)
        }
        assertEquals(200, ProviderRequestRef("s".repeat(200)).value.length)
    }

    @Test
    fun `input hash keeps field boundaries`() {
        assertNotEquals(ImageInput("a1", 1, 1).inputHash, ImageInput("a", 11, 1).inputHash)
        assertNotEquals(video.inputHash, video.copy(image = Artifact("image/png", byteArrayOf(1, 3))).inputHash)
        // 값이 바뀌면 저장된 해시와 어긋난다
        assertEquals("ccb64f44ef3fc59cc4fa281a55489ef143cac8fbf9a6c86923dc271ca7f53ad7", video.inputHash)
        assertEquals("adc78ea50542bc23fb36fabe8115419a239cf689f5314e75b34a6ea1c0a599bc", image.inputHash)
    }

    @Test
    fun `second submit with one key is exposed whatever the input is`() {
        val provider = FakeProvider()
        val first = provider.submit(provider.prepare(request(research)))
        listOf(research, image).forEach { input ->
            assertThrows(DuplicateSubmitException::class.java) { provider.submit(provider.prepare(request(input))) }
        }
        assertEquals(3, provider.submitCount(first.requestKey))
        assertEquals(first, provider.find(first.requestKey))
    }

    @Test
    fun `only one of concurrent submissions with one key is accepted`() {
        val provider = FakeProvider()
        val barrier = CyclicBarrier(8)
        val outcomes = Executors.newFixedThreadPool(8).use { pool ->
            pool.invokeAll(
                List(8) { index ->
                    Callable {
                        val prepared = provider.prepare(request(if (index % 2 == 0) research else image))
                        barrier.await()
                        runCatching { provider.submit(prepared) }
                    }
                },
            ).map { it.get() }
        }
        assertEquals(provider.find("request-1"), outcomes.mapNotNull { it.getOrNull() }.single())
        assertEquals(7, outcomes.count { it.exceptionOrNull() is DuplicateSubmitException })
        assertEquals(8, provider.submitCount("request-1"))
    }

    @Test
    fun `lost response is reconciled by key without another submission`() {
        val provider = FakeProvider(Scenario.LOSE_RESPONSE)
        val prepared = provider.prepare(request(research))
        assertThrows(ProviderResponseLostException::class.java) { provider.submit(prepared) }
        val found = requireNotNull(provider.find(prepared.requestKey))
        assertEquals(prepared.inputHash, found.inputHash)
        assertEquals(ProviderStatus.SUCCEEDED, provider.poll(found.ref))
        assertEquals(FakeProvider().run(request(research)).receipt, provider.collect(found.ref).receipt)
        assertEquals(1, provider.submitCount(prepared.requestKey))
    }

    @Test
    fun `rejected and lost requests leave no record`() {
        val rejecting = FakeProvider(Scenario.REJECT)
        val rejected = assertThrows(ProviderRejectedException::class.java) {
            rejecting.submit(rejecting.prepare(request(image)))
        }
        assertEquals(Duration.ofSeconds(30), rejected.retryAfter)
        val losing = FakeProvider(Scenario.LOSE_REQUEST)
        assertThrows(ProviderResponseLostException::class.java) { losing.submit(losing.prepare(request(image))) }
        listOf(rejecting, losing).forEach {
            assertNull(it.find("request-1"))
            assertEquals(1, it.submitCount("request-1"))
        }
    }

    @Test
    fun `accepted request has no result and an unknown request is an error`() {
        val provider = FakeProvider(Scenario.STAY_ACCEPTED)
        val submission = provider.submit(provider.prepare(request(image)))
        repeat(2) { assertEquals(ProviderStatus.ACCEPTED, provider.poll(submission.ref)) }
        assertThrows(IllegalStateException::class.java) { provider.collect(submission.ref) }
        val unknown = ProviderRequestRef("fake-unknown")
        assertThrows(UnknownProviderRequestException::class.java) { provider.poll(unknown) }
        assertThrows(UnknownProviderRequestException::class.java) { provider.collect(unknown) }
    }

    @Test
    fun `failed request has a receipt but no artifact`() {
        val provider = FakeProvider(Scenario.FAIL)
        val submission = provider.submit(provider.prepare(request(image)))
        assertEquals(ProviderStatus.FAILED, provider.poll(submission.ref))
        val result = provider.collect(submission.ref)
        assertEquals(0, result.artifacts.size)
        assertEquals(BigDecimal.ZERO, result.receipt.actual)
    }

    private fun request(input: ProviderInput, key: String = "request-1") =
        ProviderRequest(key, input, Instant.parse("2026-12-23T01:00:00Z"))

    private fun FakeProvider.run(request: ProviderRequest): ProviderResult = collect(submit(prepare(request)).ref)

    /** 계약의 모양: 금액은 10진 문자열이고 스키마 버전이 붙는다. */
    private fun UsageReceipt.toWire(): JsonNode = JsonMapper.builder()
        .withConfigOverride(BigDecimal::class.java) { it.format = JsonFormat.Value.forShape(JsonFormat.Shape.STRING) }
        .build().valueToTree<ObjectNode>(this).put("schemaVersion", 1)
}
