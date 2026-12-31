package foundry.domainlayer.asset.application.service

import foundry.domainlayer.asset.application.port.out.AssetStore
import foundry.domainlayer.asset.domain.model.ImportFormat
import foundry.domainlayer.asset.domain.model.NewAsset
import foundry.domainlayer.asset.domain.model.RightsStatus
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.storage.application.port.out.ObjectStorage
import foundry.domainlayer.storage.domain.model.FinalKey
import foundry.domainlayer.storage.domain.model.ObjectMissingException
import foundry.domainlayer.storage.domain.model.StorageUnavailableException
import foundry.global.hash.sha256Hex
import foundry.global.io.DeadlineInputStream
import foundry.global.transaction.requireNoTransaction
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.io.IOException
import java.time.Duration
import java.util.UUID

private val TRANSFER_TIMEOUT: Duration = Duration.ofMinutes(2)

/** 메모리에 모두 올리므로 제한한다. 가져오는 음성의 상한과 같다. */
private const val MAX_BYTES = 64 * 1024 * 1024

/** 만든 파일의 자리. [assetId] 를 만드는 조건에서 정하면, 기록하기 전에 멈춰도 다음 실행이 같은 자리에서 찾는다. */
class GeneratedFile(val channelId: UUID, val assetId: UUID, val format: ImportFormat) {
    internal val key = FinalKey(channelId, assetId, format.extension)
}

/** 최종 위치에 있는 것이 확인된 내용. */
class StoredFile internal constructor(val file: GeneratedFile, val bytes: ByteArray) {
    val sha256 = sha256Hex(bytes)
}

/** 서버가 만든 파일을 저장한다. [find] 와 [put] 은 트랜잭션 밖에서, [record] 는 그 파일을 쓰는 행과 같은 트랜잭션에서 부른다. */
@Service
@Profile("worker")
class GeneratedAssets(private val assets: AssetStore, private val storage: ObjectStorage) {
    /** false 면 저장소 설정이 없어 [find] 와 [put] 이 언제나 실패한다. */
    val enabled: Boolean get() = storage.enabled

    /**
     * 최종 위치의 내용. 없으면 null. `assets` 행이 있는지는 보지 않는다.
     * @throws StorageUnavailableException 있는지 알 수 없다
     */
    fun find(file: GeneratedFile): StoredFile? {
        requireNoTransaction()
        val source = try {
            storage.open(file.key)
        } catch (_: ObjectMissingException) {
            return null
        }
        val bytes = try {
            DeadlineInputStream(source, TRANSFER_TIMEOUT).use { it.readNBytes(MAX_BYTES + 1) }
        } catch (e: IOException) {
            throw StorageUnavailableException("최종 object 를 읽지 못했습니다", e)
        }
        check(bytes.size <= MAX_BYTES) { "최종 object 가 ${MAX_BYTES}바이트를 넘습니다: ${file.key.value}" }
        return StoredFile(file, bytes)
    }

    /**
     * 저장하고 최종 위치의 내용을 돌려준다. 이미 있으면 덮어쓰지 않으므로 [bytes] 와 다를 수 있다.
     * @throws StorageUnavailableException 저장됐는지 알 수 없다. [find] 로 확인한다
     */
    fun put(file: GeneratedFile, bytes: ByteArray): StoredFile {
        requireNoTransaction()
        val stored = storage.putIfAbsent(
            file.key, bytes.inputStream(), bytes.size.toLong(), file.format.mediaType, TRANSFER_TIMEOUT,
        )
        return if (stored) StoredFile(file, bytes) else checkNotNull(find(file)) { "최종 object 가 사라졌습니다: ${file.key.value}" }
    }

    /** `assets` 행을 READY 로 넣는다. 같은 ID 가 이미 있으면 DB 예외이고, 부르는 쪽의 트랜잭션도 되돌려야 한다. */
    fun record(stored: StoredFile, durationMs: Int?, sourceMode: SourceMode, rightsStatus: RightsStatus, sourceNote: String) =
        record(stored.file, stored.sha256, stored.bytes.size.toLong(), durationMs, sourceMode, rightsStatus, sourceNote)

    /** 메모리에 올리지 않는 큰 파일. 그 크기와 해시의 내용이 최종 위치에 있는 것은 부르는 쪽이 확인한다. */
    fun record(
        file: GeneratedFile, sha256: String, sizeBytes: Long,
        durationMs: Int?, sourceMode: SourceMode, rightsStatus: RightsStatus, sourceNote: String,
    ) {
        check(TransactionSynchronizationManager.isActualTransactionActive()) { "파일을 쓰는 행과 같은 트랜잭션에서 부릅니다" }
        assets.insert(
            NewAsset(
                id = file.assetId,
                channelId = file.channelId,
                kind = file.format.kind,
                mediaType = file.format.mediaType,
                objectKey = file.key,
                sha256 = sha256,
                sizeBytes = sizeBytes,
                durationMs = durationMs,
                sourceMode = sourceMode,
                rightsStatus = rightsStatus,
                sourceNote = sourceNote,
                // 바로 READY 가 되어 쓰이지 않는다. 비워 둘 수 없는 칸이다
                ttl = UPLOAD_TTL,
            ),
        )
        check(assets.markReady(file.assetId))
        // 올린 임시 파일이 없다. 비워 두면 정리 작업이 파일마다 저장소를 한 번씩 뒤진다
        assets.markPurged(file.assetId)
    }
}
