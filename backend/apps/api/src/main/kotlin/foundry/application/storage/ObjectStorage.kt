package foundry.application.storage

import java.io.InputStream
import java.time.Duration
import java.util.UUID

/** 저장소를 쓸 수 없거나 요청의 결과를 모른다. 저장됐는지는 [ObjectStorage.exists] 로 확인한다. */
class StorageUnavailableException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

class ObjectMissingException(key: ObjectKey) : RuntimeException("object 가 없습니다: ${key.value}")

/** object 의 위치. 종류를 나눠, 확정한 파일을 덮어쓰거나 지우는 호출은 컴파일되지 않는다. */
sealed interface ObjectKey {
    val value: String
}

/** 확정한 파일. `contracts/asset-ref.schema.json` 의 `objectKey` 다. */
data class FinalKey(override val value: String) : ObjectKey {
    constructor(channelId: UUID, assetId: UUID, extension: String) :
        this("channels/$channelId/assets/$assetId/original.$extension")

    val extension: String get() = value.substringAfterLast('.')

    init {
        require(value.startsWith("channels/")) { "최종 위치가 아닙니다: $value" }
    }
}

/** 확정하기 전의 파일. 올릴 때마다 새 위치를 쓴다. */
data class TempKey(override val value: String) : ObjectKey {
    init {
        require(value.startsWith("uploads/")) { "임시 위치가 아닙니다: $value" }
    }

    companion object {
        fun next(channelId: UUID, assetId: UUID) = TempKey(prefix(channelId, assetId) + UUID.randomUUID())

        /** 한 asset 이 올린 모든 임시 파일의 접두어. */
        fun prefix(channelId: UUID, assetId: UUID) = "uploads/$channelId/$assetId/"
    }
}

/** 양 끝을 포함한다. */
data class ByteRange(val first: Long, val last: Long) {
    val length: Long get() = last - first + 1
}

/** 비공개 파일 저장소. 오래 걸리므로 DB 트랜잭션 밖에서 부른다. 최종 위치를 지우는 메서드는 두지 않는다. */
interface ObjectStorage {
    /** false 면 설정이 없어 모든 호출이 [StorageUnavailableException] 이다. */
    val enabled: Boolean

    /**
     * [body] 가 예외를 던지면 연결을 끊고 아무것도 저장하지 않는다.
     * @throws StorageUnavailableException 요청이 실패했거나 [body] 를 읽지 못했다
     */
    fun put(key: TempKey, body: InputStream, length: Long, timeout: Duration)

    /** 이미 있으면 덮어쓰지 않고 false 다. 실패는 [put] 과 같다. */
    fun putIfAbsent(key: FinalKey, body: InputStream, length: Long, mediaType: String, timeout: Duration): Boolean

    /** 저장소가 없다고 답한 때만 false 다. 권한 오류와 시간 초과는 [StorageUnavailableException] 이다. */
    fun exists(key: FinalKey): Boolean

    /**
     * 다 읽지 않아도 닫으면 연결이 끊긴다. 읽다가 실패하면 IOException 이다.
     * @throws ObjectMissingException 그 위치에 파일이 없다
     */
    fun open(key: ObjectKey, range: ByteRange? = null): InputStream

    /** 이미 없어도 성공이다. */
    fun delete(key: TempKey)

    /** [TempKey.prefix] 아래를 모두 지운다. */
    fun deleteUploads(channelId: UUID, assetId: UUID)
}
