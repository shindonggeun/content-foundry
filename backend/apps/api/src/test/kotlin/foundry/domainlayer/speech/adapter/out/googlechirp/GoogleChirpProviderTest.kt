package foundry.domainlayer.speech.adapter.out.googlechirp

import foundry.domainlayer.provider.domain.model.Capability
import foundry.domainlayer.provider.domain.model.ImageInput
import foundry.domainlayer.provider.domain.model.PreparedRequest
import foundry.domainlayer.provider.domain.model.ProviderInput
import foundry.domainlayer.provider.domain.model.ProviderRejectedException
import foundry.domainlayer.provider.domain.model.ProviderRequest
import foundry.domainlayer.provider.domain.model.ProviderResponseLostException
import foundry.domainlayer.provider.domain.model.ProviderStatus
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.provider.domain.model.SpeechInput
import foundry.domainlayer.provider.domain.model.UnknownProviderRequestException
import foundry.domainlayer.provider.domain.model.UsageOutcome
import foundry.domainlayer.provider.domain.model.UsageReceipt
import foundry.domainlayer.provider.domain.model.UsageUnit
import foundry.domainlayer.speech.adapter.out.fake.FakeSpeech
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.transaction.support.TransactionSynchronizationManager
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors

/** 실제 Google 에 연결하지 않는다. 응답은 공식 문서의 모양을 옮긴 것이다. */
class GoogleChirpProviderTest {
    private val clock = Clock.fixed(Instant.parse("2026-12-31T00:00:00Z"), ZoneOffset.UTC)
    private val server = FakeSpeechServer()
    private val provider = GoogleChirpProvider(server, clock)
    private val wav = FakeSpeech().generateWav("두 초")

    @AfterEach
    fun close() = server.close()

    @Test
    fun `a request carries only the spoken text and the official voice name`() {
        server.reply(audio(wav))
        val prepared = prepare(TEXT)
        assertEquals(
            listOf("GOOGLE", SourceMode.OFFICIAL_API, UsageUnit.CHARACTERS, "chirp3-hd", BigDecimal(CHARACTERS)),
            prepared.run { listOf(this.provider, sourceMode, unit, model, estimatedMax) },
        )
        val submission = provider.submit(prepared)
        assertEquals(listOf("POST /v1/text:synthesize"), server.calls)
        val expected = """
            {"input":{"text":"API 를\n읽는 문구 😀"},"voice":{"languageCode":"ko-KR","name":"ko-KR-Chirp3-HD-Kore"},
             "audioConfig":{"audioEncoding":"LINEAR16"}}
        """
        assertEquals(json.readTree(expected), json.readTree(server.bodies.single()))

        assertEquals(submission, provider.find("key-1"))
        assertEquals("key-1" to prepared.inputHash, submission.requestKey to submission.inputHash)
        assertEquals(ProviderStatus.SUCCEEDED, provider.poll(submission.ref))
        val result = provider.collect(submission.ref)
        assertEquals("audio/wav", result.artifacts.single().mediaType)
        assertArrayEquals(wav, result.artifacts.single().bytes)
        val used = BigDecimal(CHARACTERS)
        assertEquals(
            UsageReceipt(
                "key-1", "GOOGLE", Capability.SPEECH, UsageUnit.CHARACTERS, used, used, UsageOutcome.SETTLED,
                SourceMode.OFFICIAL_API, clock.instant(), cashAmount = null, currency = null,
            ),
            result.receipt,
        )
        // 받은 배열을 바꿔도 보관한 음성은 그대로다
        result.artifacts.single().bytes.fill(1)
        assertArrayEquals(wav, provider.collect(submission.ref).artifacts.single().bytes)
        assertEquals(1, server.calls.size)
    }

    @ParameterizedTest
    @ValueSource(ints = [400, 401, 403, 422, 429])
    fun `a clear refusal is not accepted and only a rate limit tells when to retry`(status: Int) {
        server.reply("""{"error":{"message":"$SECRET $TEXT"}}""", status, retryAfter = "7")
        val refused = assertThrows(ProviderRejectedException::class.java) { provider.submit(prepare(TEXT)) }
        assertEquals(if (status == 429) Duration.ofSeconds(7) else null, refused.retryAfter)
        assertSentOnce(refused)
    }

    @ParameterizedTest
    @ValueSource(strings = ["Wed, 21 Oct 2026 07:28:00 GMT", "-1", "1.5", "99999999999999999999"])
    fun `a retry hint that is not in seconds is ignored`(header: String) {
        server.reply("{}", 429, retryAfter = header)
        assertNull(assertThrows(ProviderRejectedException::class.java) { provider.submit(prepare(TEXT)) }.retryAfter)
    }

    @ParameterizedTest
    @ValueSource(ints = [201, 302, 404, 408, 500, 502, 503, 504])
    fun `any other status leaves the outcome unknown`(status: Int) {
        server.reply("""{"audioContent":"${encoded(wav)}","error":"$SECRET"}""", status)
        assertLost()
    }

    @Test
    fun `a broken answer leaves the outcome unknown`() {
        val broken = listOf(
            "", "null", "[]", "{}", "{$SECRET", """{"audioContent":null}""", """{"audioContent":1}""", """{"audioContent":""}""",
            """{"audioContent":"$SECRET*"}""", audio(SECRET.toByteArray()), audio(wav.copyOf(wav.size - 2)),
            audio(wav.copyOf().also { it[22] = 2 }), audio(wav) + "{}", """{"audioContent":"","audioContent":"${encoded(wav)}"}""",
        )
        broken.forEachIndexed { index, body ->
            server.reply(body)
            assertLost("key-$index", calls = index + 1)
        }
    }

    @Test
    fun `a dropped connection or a cut body leaves the outcome unknown`() {
        assertLost()
        server.reply(audio(wav), missingBytes = 10)
        assertLost("key-2", calls = 2)
    }

    @Test
    fun `a timeout leaves the outcome unknown`() {
        FakeSpeechServer(Duration.ofMillis(300)).use { slow ->
            slow.silent = true
            val waiting = GoogleChirpProvider(slow, clock)
            val lost = assertThrows(ProviderResponseLostException::class.java) { waiting.submit(prepare(TEXT)) }
            assertHidden(lost)
            assertThrows(DuplicateSpeechSubmitException::class.java) { waiting.submit(prepare(TEXT)) }
            assertEquals(1, slow.calls.size)
        }
    }

    @Test
    fun `an oversized answer leaves the outcome unknown`() {
        val huge = GoogleChirpProvider(
            object : SpeechTransport {
                // 넘친 만큼이 공백이라 크기를 보지 않으면 성공한다
                override fun post(path: String, body: ByteArray, maxBytes: Int) =
                    SpeechReply(200, audio(wav).toByteArray().copyOf(maxBytes + 1).also { it.fill(' '.code.toByte(), audio(wav).length) })
            },
            clock,
        )
        assertThrows(ProviderResponseLostException::class.java) { huge.submit(prepare(TEXT)) }
    }

    @Test
    fun `an interrupted submit keeps the interrupt and is not sent again`() {
        Thread.currentThread().interrupt()
        try {
            assertThrows(ProviderResponseLostException::class.java) { provider.submit(prepare(TEXT)) }
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
        assertThrows(DuplicateSpeechSubmitException::class.java) { provider.submit(prepare(TEXT)) }
        assertTrue(server.calls.size <= 1)
    }

    @Test
    fun `one key is sent once even when submitted together`() {
        server.reply(audio(wav))
        val barrier = CyclicBarrier(8)
        val outcomes = Executors.newFixedThreadPool(8).use { pool ->
            pool.invokeAll(
                List(8) { index ->
                    Callable {
                        val prepared = prepare("문구 $index")
                        barrier.await()
                        runCatching { provider.submit(prepared) }
                    }
                },
            ).map { it.get() }
        }
        assertEquals(provider.find("key-1"), outcomes.mapNotNull { it.getOrNull() }.single())
        assertEquals(7, outcomes.count { it.exceptionOrNull() is DuplicateSpeechSubmitException })
        assertEquals(1, server.calls.size)
    }

    @Test
    fun `an input the provider would refuse is stopped before sending`() {
        val refused = listOf(
            SpeechInput("fake-ko", TEXT), SpeechInput("Kore", TEXT), SpeechInput("ko-KR-Chirp3-HD-Kore", TEXT),
            speech(""), speech(" \n"), speech("?!… 😀"), speech("가".repeat(1001)), speech("가\u0000"), speech("가\uD83D"),
            ImageInput(TEXT, 1, 1),
        )
        refused.forEach { input ->
            val failure = assertThrows(IllegalArgumentException::class.java, { provider.prepare(request(input)) }, "$input")
            assertHidden(failure)
        }
        assertEquals(BigDecimal(1000), prepare("😀".repeat(999) + "7").estimatedMax)
        // 준비한 뒤 바꾼 값도 보내지 않는다
        val changed = prepare(TEXT).copy(estimatedMax = BigDecimal.ONE)
        assertThrows(IllegalArgumentException::class.java) { provider.submit(changed) }
        assertTrue(server.calls.isEmpty())
    }

    @Test
    fun `every documented voice has our own id`() {
        val names = (
            "Achernar Achird Algenib Algieba Alnilam Aoede Autonoe Callirrhoe Charon Despina Enceladus Erinome Fenrir Gacrux " +
                "Iapetus Kore Laomedeia Leda Orus Pulcherrima Puck Rasalgethi Sadachbia Sadaltager Schedar Sulafat Umbriel " +
                "Vindemiatrix Zephyr Zubenelgenubi"
            ).split(" ")
        assertEquals(30, names.toSet().size)
        names.forEach { name ->
            server.reply(audio(wav))
            provider.submit(provider.prepare(request(SpeechInput("chirp3-hd-${name.lowercase()}", TEXT), name)))
            val voice = json.readTree(server.bodies.last())["voice"]["name"].asString()
            assertEquals("ko-KR-Chirp3-HD-$name", voice)
        }
    }

    @Test
    fun `nothing is sent inside a transaction`() {
        TransactionSynchronizationManager.setActualTransactionActive(true)
        try {
            assertThrows(IllegalStateException::class.java) { provider.submit(prepare(TEXT)) }
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false)
        }
        assertTrue(server.calls.isEmpty())
        server.reply(audio(wav))
        provider.submit(prepare(TEXT))
    }

    @Test
    fun `only recent results are kept and a dropped one is not bought again`() {
        val small = GoogleChirpProvider(server, clock, maxHeldBytes = 2L * wav.size)
        val refs = (1..3).map {
            server.reply(audio(wav))
            small.submit(prepare(TEXT, "key-$it")).ref
        }
        assertNull(small.find("key-1"))
        assertThrows(UnknownProviderRequestException::class.java) { small.poll(refs[0]) }
        assertThrows(UnknownProviderRequestException::class.java) { small.collect(refs[0]) }
        refs.drop(1).forEach { assertEquals(1, small.collect(it).artifacts.size) }
        assertThrows(DuplicateSpeechSubmitException::class.java) { small.submit(prepare(TEXT)) }
        assertEquals(3, server.calls.size)

        // 하나가 한도보다 커도 방금 값을 치른 음성은 받을 수 있다
        val tiny = GoogleChirpProvider(server, clock, maxHeldBytes = 1)
        server.reply(audio(wav))
        assertEquals(1, tiny.collect(tiny.submit(prepare(TEXT)).ref).artifacts.size)
    }

    private fun assertLost(key: String = "key-1", calls: Int = 1) =
        assertSentOnce(assertThrows(ProviderResponseLostException::class.java) { provider.submit(prepare(TEXT, key)) }, key, calls)

    /** 기록이 남지 않고, 같은 키로는 다시 보내지 않는다. */
    private fun assertSentOnce(failure: Throwable, key: String = "key-1", calls: Int = 1) {
        assertHidden(failure)
        assertNull(provider.find(key))
        assertThrows(DuplicateSpeechSubmitException::class.java) { provider.submit(prepare(TEXT, key)) }
        assertEquals(calls, server.calls.size)
    }

    private fun assertHidden(failure: Throwable) {
        assertNull(failure.cause)
        listOf(SECRET, TEXT, "😀").forEach { assertFalse(it in failure.message.orEmpty(), failure.message) }
    }

    private fun prepare(text: String, key: String = "key-1"): PreparedRequest = provider.prepare(request(speech(text), key))

    private fun speech(text: String) = SpeechInput("chirp3-hd-kore", text)

    private fun request(input: ProviderInput, key: String = "key-1") =
        ProviderRequest(key, input, clock.instant())

    private fun audio(bytes: ByteArray) = """{"audioContent":"${encoded(bytes)}"}"""

    private fun encoded(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)

    private companion object {
        const val TEXT = "API 를\n읽는 문구 😀"
        const val CHARACTERS = 13
        const val SECRET = "provider-detail"
        val json: JsonMapper = JsonMapper.builder().build()
    }
}
