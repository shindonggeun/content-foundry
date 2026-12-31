package foundry.domainlayer.storage.application.port.out

import foundry.domainlayer.storage.domain.model.ByteRange
import foundry.domainlayer.storage.domain.model.FinalKey
import foundry.domainlayer.storage.domain.model.ObjectKey
import foundry.domainlayer.storage.domain.model.ObjectMissingException
import foundry.domainlayer.storage.domain.model.StorageUnavailableException
import foundry.domainlayer.storage.domain.model.TempKey
import java.io.InputStream
import java.time.Duration
import java.util.UUID

/** 비공개 파일 저장소. 오래 걸리므로 DB 트랜잭션 밖에서 부른다. */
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

    /** DB에 삭제를 기록한 확정 파일만 정리한다. 이미 없어도 성공이다. */
    fun deleteFinal(key: FinalKey) {
        throw StorageUnavailableException("확정 파일 삭제를 지원하지 않습니다")
    }

    /** [TempKey.prefix] 아래를 모두 지운다. */
    fun deleteUploads(channelId: UUID, assetId: UUID)
}
