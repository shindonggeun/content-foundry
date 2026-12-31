package foundry.domainlayer.storage.adapter.out.s3

import foundry.domainlayer.storage.application.port.out.ObjectStorage
import foundry.domainlayer.storage.domain.model.ByteRange
import foundry.domainlayer.storage.domain.model.FinalKey
import foundry.domainlayer.storage.domain.model.ObjectKey
import foundry.domainlayer.storage.domain.model.ObjectMissingException
import foundry.domainlayer.storage.domain.model.StorageUnavailableException
import foundry.domainlayer.storage.domain.model.TempKey
import software.amazon.awssdk.core.ResponseInputStream
import software.amazon.awssdk.core.exception.SdkException
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.http.ExecutableHttpRequest
import software.amazon.awssdk.http.HttpExecuteRequest
import software.amazon.awssdk.http.HttpExecuteResponse
import software.amazon.awssdk.http.SdkHttpClient
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.GetObjectResponse
import software.amazon.awssdk.services.s3.model.NoSuchKeyException
import software.amazon.awssdk.services.s3.model.PutObjectRequest
import software.amazon.awssdk.services.s3.model.S3Exception
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.time.Duration
import java.util.UUID

/** MinIO(S3 API). 클라이언트 설정은 [StorageConfig] 에 있다. */
class S3ObjectStorage(private val s3: S3Client, private val bucket: String) : ObjectStorage, AutoCloseable {
    override val enabled get() = true

    override fun put(key: TempKey, body: InputStream, length: Long, timeout: Duration) = orUnavailable {
        s3.putObject(putRequest(key, timeout).build(), RequestBody.fromInputStream(body, length))
        Unit
    }

    /** 오류 코드가 아니라 상태로 판정한다. 본문을 보내기 전에 거절되면 오류 코드가 비어 온다. */
    override fun putIfAbsent(
        key: FinalKey,
        body: InputStream,
        length: Long,
        mediaType: String,
        timeout: Duration,
    ): Boolean = orUnavailable {
        val request = putRequest(key, timeout).contentType(mediaType).ifNoneMatch("*").build()
        try {
            s3.putObject(request, RequestBody.fromInputStream(body, length))
            true
        } catch (e: S3Exception) {
            if (e.statusCode() != PRECONDITION_FAILED) throw e
            false
        }
    }

    override fun exists(key: FinalKey): Boolean = orUnavailable {
        try {
            s3.headObject { it.bucket(bucket).key(key.value) }
            true
        } catch (_: NoSuchKeyException) {
            false
        }
    }

    override fun open(key: ObjectKey, range: ByteRange?): InputStream = orUnavailable {
        try {
            ObjectStream(
                s3.getObject { request ->
                    request.bucket(bucket).key(key.value)
                    range?.let { request.range("bytes=${it.first}-${it.last}") }
                },
            )
        } catch (_: NoSuchKeyException) {
            throw ObjectMissingException(key)
        }
    }

    override fun delete(key: TempKey) = delete(key.value)

    override fun deleteFinal(key: FinalKey) = delete(key.value)

    override fun deleteUploads(channelId: UUID, assetId: UUID) = orUnavailable {
        s3.listObjectsV2Paginator { it.bucket(bucket).prefix(TempKey.prefix(channelId, assetId)) }
            .contents().forEach { delete(it.key()) }
    }

    override fun close() = s3.close()

    private fun delete(key: String) = orUnavailable {
        s3.deleteObject { it.bucket(bucket).key(key) }
        Unit
    }

    private fun putRequest(key: ObjectKey, timeout: Duration): PutObjectRequest.Builder =
        PutObjectRequest.builder().bucket(bucket).key(key.value).overrideConfiguration { it.apiCallTimeout(timeout) }

    private fun <T> orUnavailable(call: () -> T): T = try {
        call()
    } catch (e: SdkException) {
        throw StorageUnavailableException("저장소 요청이 실패했습니다", e)
    }

    private companion object {
        const val PRECONDITION_FAILED = 412
    }
}

/**
 * 남은 본문을 읽어 버리지 않고 연결을 끊는다. SDK 예외도 읽기 실패로 바꾼다.
 * SDK 는 본문이 다 오기 전에 연결이 닫혀도 정상으로 끝난 것처럼 알려 준다. 온전한 파일을 짧은 파일로 보지 않게 센다.
 */
private class ObjectStream(private val response: ResponseInputStream<*>) : FilterInputStream(response) {
    private var received = 0L

    override fun read(): Int = orIoFailure { super.read() }.also { received(if (it < 0) -1 else 1) }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        orIoFailure { super.read(buffer, offset, length) }.also(::received)

    private fun received(count: Int) {
        if (count >= 0) {
            received += count
            return
        }
        val expected = (response.response() as? GetObjectResponse)?.contentLength() ?: return
        if (received < expected) throw IOException("저장소가 ${expected}바이트 중 ${received}바이트만 보냈습니다")
    }

    override fun close() = response.abort()

    private fun orIoFailure(read: () -> Int): Int = try {
        read()
    } catch (e: SdkException) {
        throw IOException(e)
    }
}

/**
 * 실패한 요청의 연결을 바로 끊는다. SDK 는 본문 스트림이 실패해도 연결을 닫지 않고, 조건부 PUT 이 그렇게 끊기면
 * MinIO 가 그 키를 잠근 채 남은 본문을 기다려 같은 키의 다음 요청이 멈춘다.
 */
class AbortingHttpClient(private val delegate: SdkHttpClient) : SdkHttpClient {
    override fun prepareRequest(request: HttpExecuteRequest): ExecutableHttpRequest {
        val prepared = delegate.prepareRequest(request)
        return object : ExecutableHttpRequest {
            override fun call(): HttpExecuteResponse = try {
                prepared.call()
            } catch (e: Exception) {
                prepared.abort()
                throw e
            }

            override fun abort() = prepared.abort()
        }
    }

    override fun clientName(): String = delegate.clientName()

    override fun close() = delegate.close()
}

/** `STORAGE_*` 를 비워 둔 때. 나머지 API 는 그대로 동작한다. */
object DisabledObjectStorage : ObjectStorage {
    override val enabled get() = false

    override fun put(key: TempKey, body: InputStream, length: Long, timeout: Duration) = unavailable()

    override fun putIfAbsent(key: FinalKey, body: InputStream, length: Long, mediaType: String, timeout: Duration) =
        unavailable()

    override fun exists(key: FinalKey) = unavailable()

    override fun open(key: ObjectKey, range: ByteRange?) = unavailable()

    override fun delete(key: TempKey) = unavailable()

    override fun deleteUploads(channelId: UUID, assetId: UUID) = unavailable()

    private fun unavailable(): Nothing = throw StorageUnavailableException("저장소가 설정되지 않았습니다")
}
