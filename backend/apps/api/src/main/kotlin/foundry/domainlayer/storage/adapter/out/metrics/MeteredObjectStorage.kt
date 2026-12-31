package foundry.domainlayer.storage.adapter.out.metrics

import foundry.domainlayer.storage.application.port.out.ObjectStorage
import foundry.domainlayer.storage.domain.model.ByteRange
import foundry.domainlayer.storage.domain.model.FinalKey
import foundry.domainlayer.storage.domain.model.ObjectKey
import foundry.domainlayer.storage.domain.model.ObjectMissingException
import foundry.domainlayer.storage.domain.model.StorageUnavailableException
import foundry.domainlayer.storage.domain.model.TempKey
import foundry.global.metrics.CallOperation
import foundry.global.metrics.CallOperation.DELETE
import foundry.global.metrics.CallOperation.DELETE_UPLOADS
import foundry.global.metrics.CallOperation.EXISTS
import foundry.global.metrics.CallOperation.OPEN
import foundry.global.metrics.CallOperation.PUT
import foundry.global.metrics.CallOperation.PUT_IF_ABSENT
import foundry.global.metrics.CallOutcome
import foundry.global.metrics.CallTarget
import foundry.global.metrics.ExternalCallMetrics
import java.io.InputStream
import java.time.Duration
import java.util.UUID

/** put 에는 클라이언트가 올리는 시간이 들어가고, open 은 응답을 받기 시작할 때까지다. */
class MeteredObjectStorage(private val storage: ObjectStorage, private val calls: ExternalCallMetrics) :
    ObjectStorage by storage, AutoCloseable {
    init {
        calls.register(
            CallTarget.STORAGE, listOf(CallOutcome.OK, CallOutcome.UNAVAILABLE, CallOutcome.NOT_FOUND, CallOutcome.ERROR),
            PUT, PUT_IF_ABSENT, EXISTS, OPEN, DELETE, DELETE_UPLOADS,
        )
    }

    override fun put(key: TempKey, body: InputStream, length: Long, timeout: Duration) =
        timed(PUT) { storage.put(key, body, length, timeout) }

    override fun putIfAbsent(key: FinalKey, body: InputStream, length: Long, mediaType: String, timeout: Duration) =
        timed(PUT_IF_ABSENT) { storage.putIfAbsent(key, body, length, mediaType, timeout) }

    override fun exists(key: FinalKey) = timed(EXISTS) { storage.exists(key) }

    override fun open(key: ObjectKey, range: ByteRange?) = timed(OPEN) { storage.open(key, range) }

    override fun delete(key: TempKey) = timed(DELETE) { storage.delete(key) }

    override fun deleteFinal(key: FinalKey) = timed(DELETE) { storage.deleteFinal(key) }

    override fun deleteUploads(channelId: UUID, assetId: UUID) = timed(DELETE_UPLOADS) { storage.deleteUploads(channelId, assetId) }

    /** Spring 은 빈인 이 객체만 닫는다. */
    override fun close() {
        (storage as? AutoCloseable)?.close()
    }

    private fun <T> timed(operation: CallOperation, call: () -> T): T =
        calls.timed(CallTarget.STORAGE, operation, ::outcomeOf, call)
}

private fun outcomeOf(failure: Throwable) = when (failure) {
    is StorageUnavailableException -> CallOutcome.UNAVAILABLE
    is ObjectMissingException -> CallOutcome.NOT_FOUND
    else -> CallOutcome.ERROR
}
