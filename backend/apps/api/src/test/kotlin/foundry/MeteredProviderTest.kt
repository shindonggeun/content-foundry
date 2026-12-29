package foundry

import foundry.domainlayer.provider.adapter.out.fake.FakeProvider
import foundry.domainlayer.provider.adapter.out.fake.FakeProvider.Scenario
import foundry.domainlayer.provider.adapter.out.metrics.MeteredProvider
import foundry.domainlayer.provider.application.port.out.ProviderPort
import foundry.domainlayer.provider.domain.model.ImageInput
import foundry.domainlayer.provider.domain.model.PreparedRequest
import foundry.domainlayer.provider.domain.model.ProviderRejectedException
import foundry.domainlayer.provider.domain.model.ProviderRequest
import foundry.domainlayer.provider.domain.model.ProviderRequestRef
import foundry.domainlayer.provider.domain.model.ProviderResponseLostException
import foundry.domainlayer.provider.domain.model.ProviderUnavailableException
import foundry.domainlayer.provider.domain.model.UnknownProviderRequestException
import foundry.domainlayer.storage.adapter.out.metrics.MeteredObjectStorage
import foundry.domainlayer.storage.adapter.out.s3.DisabledObjectStorage
import foundry.domainlayer.storage.application.port.out.ObjectStorage
import foundry.domainlayer.storage.domain.model.ByteRange
import foundry.domainlayer.storage.domain.model.FinalKey
import foundry.domainlayer.storage.domain.model.ObjectKey
import foundry.domainlayer.storage.domain.model.ObjectMissingException
import foundry.domainlayer.storage.domain.model.StorageUnavailableException
import foundry.domainlayer.storage.domain.model.TempKey
import foundry.global.metrics.CallTarget
import foundry.global.metrics.ExternalCallMetrics
import io.micrometer.core.instrument.Timer
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import java.io.IOException
import java.io.InputStream
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** 외부 호출을 잴 때 결과를 포트의 계약대로 나누고, 호출자가 볼 값과 예외는 바꾸지 않는다. */
@ExtendWith(OutputCaptureExtension::class)
class MeteredProviderTest {
    private val registry = SimpleMeterRegistry()
    private val calls = ExternalCallMetrics(registry)
    private val request = ProviderRequest("request-1", ImageInput("PROMPT-CANARY", 16, 9), Instant.EPOCH)

    @Test
    fun `successful calls return what the provider returned`() {
        val fake = FakeProvider()
        val provider = metered(fake)
        val prepared = provider.prepare(request)
        assertEquals(fake.prepare(request), prepared)
        assertEquals(fake.capabilities(), provider.capabilities())
        val submission = provider.submit(prepared)
        assertEquals(1, fake.submitCount("request-1"), "한 번만 제출한다")
        assertEquals(submission, provider.find("request-1"))
        assertEquals(null, provider.find("request-2"))
        provider.poll(submission.ref)
        assertEquals(1, provider.collect(submission.ref).artifacts.size)
        assertEquals(mapOf("submit ok" to 1L, "find ok" to 2L, "poll ok" to 1L, "collect ok" to 1L), counted())
    }

    /** 제출의 예외는 거절만 확실하다. 나머지를 오류로 세면 다시 보내도 되는 것으로 읽힌다. */
    @Test
    fun `only a refusal is a known result of a submit`(output: CapturedOutput) {
        val rejecting = metered(FakeProvider(Scenario.REJECT))
        assertThrows(ProviderRejectedException::class.java) { rejecting.submit(rejecting.prepare(request)) }
        val losing = metered(FakeProvider(Scenario.LOSE_RESPONSE))
        assertThrows(ProviderResponseLostException::class.java) { losing.submit(losing.prepare(request)) }
        assertThrows(RuntimeException::class.java) { losing.submit(losing.prepare(request)) }
        val unavailable = ProviderUnavailableException(IOException())
        val failing = metered(failing(unavailable))
        assertSame(unavailable, thrownBy { failing.submit(FakeProvider().prepare(request)) })
        assertEquals(mapOf("submit rejected" to 1L, "submit lost" to 3L), counted())
        assertFalse("CANARY" in output.all, output.all)
    }

    @Test
    fun `failed queries keep the same exception`() {
        val ref = ProviderRequestRef("ref-1")
        listOf(
            ProviderUnavailableException(IOException()) to "unavailable",
            UnknownProviderRequestException(ref) to "not_found",
            IllegalStateException() to "error",
        ).forEach { (failure, outcome) ->
            registry.clear()
            val provider = metered(failing(failure))
            assertSame(failure, thrownBy { provider.poll(ref) })
            assertSame(failure, thrownBy { provider.collect(ref) })
            assertSame(failure, thrownBy { provider.find("request-1") })
            assertEquals(mapOf("poll $outcome" to 1L, "collect $outcome" to 1L, "find $outcome" to 1L), counted())
        }
    }

    @Test
    fun `storage calls are counted and keep their results`() {
        val key = FinalKey(UUID.randomUUID(), UUID.randomUUID(), "png")
        val temp = TempKey.next(UUID.randomUUID(), UUID.randomUUID())
        val working = StubStorage()
        val storage = MeteredObjectStorage(working, calls)
        assertTrue(storage.enabled)
        storage.put(temp, InputStream.nullInputStream(), 0, Duration.ZERO)
        assertFalse(storage.putIfAbsent(key, InputStream.nullInputStream(), 0, "image/png", Duration.ZERO))
        assertTrue(storage.exists(key))
        assertSame(working.body, storage.open(key, ByteRange(1, 2)))
        storage.delete(temp)
        storage.deleteUploads(UUID.randomUUID(), UUID.randomUUID())
        val operations = listOf("put", "put_if_absent", "exists", "open", "delete", "delete_uploads")
        assertEquals(operations.associate { "$it ok" to 1L }, counted())
    }

    @Test
    fun `storage failures keep the same exception`() {
        val key = FinalKey(UUID.randomUUID(), UUID.randomUUID(), "png")
        assertThrows(StorageUnavailableException::class.java) { MeteredObjectStorage(DisabledObjectStorage, calls).exists(key) }
        val missing = ObjectMissingException(key)
        val storage = MeteredObjectStorage(StubStorage { throw missing }, calls)
        assertSame(missing, thrownBy { storage.open(key) })
        assertEquals(mapOf("exists unavailable" to 1L, "open not_found" to 1L), counted())
    }

    /** 처음 생긴 미터는 첫 건을 세지 못한다. 그 호출에서 생길 수 없는 결과는 만들지 않는다. */
    @Test
    fun `every possible outcome has a meter before the first call`() {
        metered(FakeProvider())
        MeteredObjectStorage(DisabledObjectStorage, calls)
        val queried = listOf("ok", "unavailable", "not_found", "error")
        val expected = listOf("ok", "rejected", "lost").map { "provider_fake submit $it" } +
            listOf("poll", "collect", "find").flatMap { operation -> queried.map { "provider_fake $operation $it" } } +
            listOf("put", "put_if_absent", "exists", "open", "delete", "delete_uploads")
                .flatMap { operation -> queried.map { "storage $operation $it" } }
        val created = registry.meters.filterIsInstance<Timer>()
            .map { timer -> listOf("target", "operation", "outcome").joinToString(" ") { timer.id.getTag(it)!! } }
        assertEquals(expected.sorted(), created.sorted())
    }

    /** Spring 은 감싼 쪽만 닫는다. 넘기지 않으면 S3 연결이 남는다. */
    @Test
    fun `closing the metered storage closes the real one`() {
        val real = StubStorage()
        MeteredObjectStorage(real, calls).close()
        assertTrue(real.closed)
        MeteredObjectStorage(DisabledObjectStorage, calls).close()
    }

    private fun metered(provider: ProviderPort) = MeteredProvider(provider, CallTarget.PROVIDER_FAKE, calls)

    private fun failing(failure: Exception) = object : ProviderPort by FakeProvider() {
        override fun submit(prepared: PreparedRequest) = throw failure
        override fun poll(ref: ProviderRequestRef) = throw failure
        override fun collect(ref: ProviderRequestRef) = throw failure
        override fun find(requestKey: String) = throw failure
    }

    private fun thrownBy(call: () -> Unit): Throwable = assertThrows(Throwable::class.java) { call() }

    private fun counted(): Map<String, Long> = registry.meters.filterIsInstance<Timer>().filter { it.count() > 0 }
        .associate { "${it.id.getTag("operation")} ${it.id.getTag("outcome")}" to it.count() }

    private class StubStorage(private val onOpen: () -> Unit = {}) : ObjectStorage, AutoCloseable {
        val body: InputStream = InputStream.nullInputStream()
        var closed = false
        override val enabled = true
        override fun put(key: TempKey, body: InputStream, length: Long, timeout: Duration) = Unit
        override fun putIfAbsent(key: FinalKey, body: InputStream, length: Long, mediaType: String, timeout: Duration) = false
        override fun exists(key: FinalKey) = true
        override fun open(key: ObjectKey, range: ByteRange?): InputStream = body.also { onOpen() }
        override fun delete(key: TempKey) = Unit
        override fun deleteUploads(channelId: UUID, assetId: UUID) = Unit
        override fun close() {
            closed = true
        }
    }
}
