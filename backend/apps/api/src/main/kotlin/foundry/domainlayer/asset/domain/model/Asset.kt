package foundry.domainlayer.asset.domain.model

import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.storage.domain.model.FinalKey
import foundry.domainlayer.storage.domain.model.TempKey
import java.time.Duration
import java.time.Instant
import java.util.UUID

enum class AssetKind { IMAGE, VIDEO, AUDIO, CAPTION }

/** READY 와 EXPIRED 는 바뀌지 않는다. 뜻은 `docs/contracts.md` 에 있다. */
enum class AssetStatus { PENDING, READY, EXPIRED }

enum class RightsStatus { REVIEW_REQUIRED, CLEARED, NOT_PUBLISHABLE }

/** 저장한 파일 하나. 채널, 형식, 위치, 해시, 크기는 바뀌지 않는다. */
class Asset(
    val id: UUID,
    val channelId: UUID,
    val kind: AssetKind,
    val mediaType: String,
    val objectKey: FinalKey,
    val sha256: String,
    val sizeBytes: Long,
    val durationMs: Int?,
    val sourceMode: SourceMode,
    val rightsStatus: RightsStatus,
    val sourceNote: String?,
    val status: AssetStatus,
    /** 마지막으로 확인을 통과한 임시 파일. */
    val tempKey: TempKey?,
    /** 올리기와 확정의 마감. */
    val expiresAt: Instant,
    /** 읽은 때의 DB 시각으로 마감이 지났다. */
    val overdue: Boolean,
    val readyAt: Instant?,
    val createdAt: Instant,
)

/** [ttl] 안에 올리고 확정해야 한다. */
class NewAsset(
    val id: UUID,
    val channelId: UUID,
    val kind: AssetKind,
    val mediaType: String,
    val objectKey: FinalKey,
    val sha256: String,
    val sizeBytes: Long,
    val durationMs: Int?,
    val sourceMode: SourceMode,
    val rightsStatus: RightsStatus,
    val sourceNote: String,
    val ttl: Duration,
)

class AssetLocation(val channelId: UUID, val assetId: UUID)

/** 목록에서 한 파일의 자리. 확정한 시각이 같으면 [id] 로 가른다. */
class AssetPosition(val readyAt: Instant, val id: UUID)

/** 확정한 파일의 수와 크기의 합. */
class KindUsage(val kind: AssetKind, val fileCount: Long, val totalBytes: Long)

/** 지금 상태에서 할 수 없는 요청. [message] 를 그대로 응답에 적는다. */
class AssetStateConflictException(override val message: String) : RuntimeException(message)

/** 요청 본문을 끝까지 받지 못했다. */
class UploadInterruptedException(cause: Throwable) : RuntimeException("본문을 끝까지 받지 못했습니다", cause)
