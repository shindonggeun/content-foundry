package foundry.domainlayer.speech.domain.model

import foundry.domainlayer.channel.domain.model.VOICE_IDS
import foundry.domainlayer.provider.adapter.out.fake.FakeProvider
import foundry.domainlayer.provider.application.port.out.ProviderPort
import foundry.domainlayer.provider.domain.model.ProviderRequest
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.provider.domain.model.SpeechInput
import foundry.domainlayer.speech.adapter.out.googlechirp.GoogleChirpProvider
import foundry.domainlayer.speech.adapter.out.googlechirp.SpeechReply
import foundry.domainlayer.speech.adapter.out.googlechirp.SpeechTransport
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant

private const val TEXT = "안녕하세요 😀"

class SpeechVoiceTest {
    private val fake = voice("fake-ko")
    private val kore = voice("chirp3-hd-kore")

    /** 어긋나면 만든 음성의 키가 계획한 줄의 키와 달라 같은 줄을 다시 산다. */
    @Test
    fun `the table says what each adapter answers`() {
        val transport = object : SpeechTransport {
            override fun post(path: String, body: ByteArray, maxBytes: Int): SpeechReply = error("보내지 않는다")
        }
        assertAnswers(FakeProvider(), fake)
        assertEquals(30, CHIRP_VOICES.size)
        CHIRP_VOICES.keys.forEach { assertAnswers(GoogleChirpProvider(transport, Clock.systemUTC()), voice(it)) }
        assertEquals(listOf(false, true), listOf(fake, kore).map { it.commercialUse })
    }

    @Test
    fun `every selectable voice is known and nothing stands in for an unknown one`() {
        VOICE_IDS.forEach { assertNotNull(SpeechVoice.find(it), it) }
        listOf("", "Kore", "chirp3-hd-", "chirp3-hd-Kore", "chirp3-hd-nobody").forEach { assertNull(SpeechVoice.find(it), it) }
    }

    /** 값이 바뀌면 이미 만든 음성을 찾지 못한다. 규칙을 바꾸려면 접두어를 올린다. */
    @Test
    fun `line keys are fixed`() {
        assertEquals("8a2967c0dda25793cb0c820ebf9628ece83f9267290e0f2a23b35c9a4fc3b498", fake.lineKey(TEXT))
        assertEquals("f688a9198527ab208901d405957cb3266299b3c1b630e7adf9046c94ad560a17", kore.lineKey(TEXT))
        val others = listOf(
            kore.copy(id = "chirp3-hd-puck"), kore.copy(provider = "OTHER"), kore.copy(model = "chirp4"),
            kore.copy(sourceMode = SourceMode.MOCK), kore.copy(commercialUse = false),
        ).map { it.lineKey(TEXT) } + kore.lineKey("$TEXT ") + kore.lineKey(TEXT)
        assertEquals(7, others.toSet().size)
    }

    private fun voice(id: String) = checkNotNull(SpeechVoice.find(id))

    private fun assertAnswers(provider: ProviderPort, voice: SpeechVoice) {
        val prepared = provider.prepare(ProviderRequest("key", SpeechInput(voice.id, TEXT), Instant.EPOCH))
        assertEquals(
            Triple(prepared.provider, prepared.model, prepared.sourceMode), Triple(voice.provider, voice.model, voice.sourceMode), voice.id,
        )
    }
}
