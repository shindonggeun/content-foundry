package foundry.adapter.metrics

import foundry.adapter.metrics.CallOperation.COLLECT
import foundry.adapter.metrics.CallOperation.DELETE
import foundry.adapter.metrics.CallOperation.DELETE_UPLOADS
import foundry.adapter.metrics.CallOperation.EXISTS
import foundry.adapter.metrics.CallOperation.FIND
import foundry.adapter.metrics.CallOperation.OPEN
import foundry.adapter.metrics.CallOperation.POLL
import foundry.adapter.metrics.CallOperation.PUT
import foundry.adapter.metrics.CallOperation.PUT_IF_ABSENT
import foundry.adapter.metrics.CallOperation.SUBMIT
import foundry.application.provider.PreparedRequest
import foundry.application.provider.ProviderPort
import foundry.application.provider.ProviderRejectedException
import foundry.application.provider.ProviderRequest
import foundry.application.provider.ProviderRequestRef
import foundry.application.provider.ProviderUnavailableException
import foundry.application.provider.UnknownProviderRequestException
import foundry.application.storage.ByteRange
import foundry.application.storage.FinalKey
import foundry.application.storage.ObjectKey
import foundry.application.storage.ObjectMissingException
import foundry.application.storage.ObjectStorage
import foundry.application.storage.StorageUnavailableException
import foundry.application.storage.TempKey
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import java.io.InputStream
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit

enum class CallTarget { PROVIDER_FAKE, STORAGE }

enum class CallOperation { SUBMIT, POLL, COLLECT, FIND, PUT, PUT_IF_ABSENT, EXISTS, OPEN, DELETE, DELETE_UPLOADS }

enum class CallOutcome { OK, REJECTED, LOST, UNAVAILABLE, NOT_FOUND, ERROR }

/** 외부 호출의 시간과 결과. 요청 객체와 예외 메시지에는 프롬프트나 주소가 있어 어디에도 적지 않는다. */
class ExternalCallMetrics(private val registry: MeterRegistry) {
    /** 첫 실패부터 셀 수 있게 [operations] 에서 생길 수 있는 결과의 미터를 모두 만든다. */
    fun register(target: CallTarget, vararg operations: CallOperation) = operations.forEach { operation ->
        val outcomes = if (operation == SUBMIT) {
            listOf(CallOutcome.OK, CallOutcome.REJECTED, CallOutcome.LOST)
        } else {
            listOf(CallOutcome.OK, CallOutcome.UNAVAILABLE, CallOutcome.NOT_FOUND, CallOutcome.ERROR)
        }
        outcomes.forEach { timer(target, operation, it) }
    }

    fun <T> timed(target: CallTarget, operation: CallOperation, call: () -> T): T {
        val started = System.nanoTime()
        var outcome = CallOutcome.OK
        try {
            return call()
        } catch (failure: Throwable) {
            outcome = outcomeOf(operation, failure)
            throw failure
        } finally {
            val elapsed = System.nanoTime() - started
            recording { timer(target, operation, outcome).record(elapsed, TimeUnit.NANOSECONDS) }
        }
    }

    /** 제출은 [ProviderRejectedException] 만 접수되지 않은 것이 확실하고 나머지는 모두 결과를 모른다(ProviderPort). */
    private fun outcomeOf(operation: CallOperation, failure: Throwable) = when {
        operation == SUBMIT -> if (failure is ProviderRejectedException) CallOutcome.REJECTED else CallOutcome.LOST
        failure is ProviderUnavailableException || failure is StorageUnavailableException -> CallOutcome.UNAVAILABLE
        failure is UnknownProviderRequestException || failure is ObjectMissingException -> CallOutcome.NOT_FOUND
        else -> CallOutcome.ERROR
    }

    private fun timer(target: CallTarget, operation: CallOperation, outcome: CallOutcome) =
        Timer.builder("foundry.external.call")
            .tags("target", target.label, "operation", operation.label, "outcome", outcome.label)
            .serviceLevelObjectives(*BUCKETS).register(registry)

    private companion object {
        val BUCKETS = seconds(0.1, 0.5, 2.0, 10.0, 30.0, 120.0, 600.0)
    }
}

/** [ProviderPort.prepare] 는 외부 호출이 아니라 재지 않는다. */
class MeteredProvider(
    val provider: ProviderPort,
    private val target: CallTarget,
    private val calls: ExternalCallMetrics,
) : ProviderPort {
    init {
        calls.register(target, SUBMIT, POLL, COLLECT, FIND)
    }

    override fun capabilities() = provider.capabilities()

    override fun prepare(request: ProviderRequest) = provider.prepare(request)

    override fun submit(prepared: PreparedRequest) = calls.timed(target, SUBMIT) { provider.submit(prepared) }

    override fun poll(ref: ProviderRequestRef) = calls.timed(target, POLL) { provider.poll(ref) }

    override fun collect(ref: ProviderRequestRef) = calls.timed(target, COLLECT) { provider.collect(ref) }

    override fun find(requestKey: String) = calls.timed(target, FIND) { provider.find(requestKey) }
}

/** put 에는 클라이언트가 올리는 시간이 들어가고, open 은 응답을 받기 시작할 때까지다. */
class MeteredObjectStorage(private val storage: ObjectStorage, private val calls: ExternalCallMetrics) : ObjectStorage, AutoCloseable {
    init {
        calls.register(CallTarget.STORAGE, PUT, PUT_IF_ABSENT, EXISTS, OPEN, DELETE, DELETE_UPLOADS)
    }

    override val enabled get() = storage.enabled

    override fun put(key: TempKey, body: InputStream, length: Long, timeout: Duration) =
        timed(PUT) { storage.put(key, body, length, timeout) }

    override fun putIfAbsent(key: FinalKey, body: InputStream, length: Long, mediaType: String, timeout: Duration) =
        timed(PUT_IF_ABSENT) { storage.putIfAbsent(key, body, length, mediaType, timeout) }

    override fun exists(key: FinalKey) = timed(EXISTS) { storage.exists(key) }

    override fun open(key: ObjectKey, range: ByteRange?) = timed(OPEN) { storage.open(key, range) }

    override fun delete(key: TempKey) = timed(DELETE) { storage.delete(key) }

    override fun deleteUploads(channelId: UUID, assetId: UUID) = timed(DELETE_UPLOADS) { storage.deleteUploads(channelId, assetId) }

    /** Spring 은 빈인 이 객체만 닫는다. */
    override fun close() {
        (storage as? AutoCloseable)?.close()
    }

    private fun <T> timed(operation: CallOperation, call: () -> T): T = calls.timed(CallTarget.STORAGE, operation, call)
}
