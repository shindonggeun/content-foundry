package foundry.application.asset

import foundry.application.provider.SourceMode
import foundry.application.storage.FinalKey
import foundry.application.storage.TempKey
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

/** 시각은 모두 DB 서버 기준이다. */
interface AssetStore {
    fun insert(asset: NewAsset): Asset

    /** 없거나 [userId] 가 그 채널의 멤버가 아니면 null. */
    fun findByMember(assetId: UUID, userId: UUID): Asset?

    /** READY 를 최근에 확정한 것부터 [after] 다음 자리에서 [limit] 개까지. */
    fun findReady(
        channelId: UUID,
        kind: AssetKind?,
        rightsStatus: RightsStatus?,
        after: AssetPosition?,
        limit: Int,
    ): List<Asset>

    /** READY 의 합계. 파일이 없는 종류는 빠진다. */
    fun usageByKind(channelId: UUID): List<KindUsage>

    /** PENDING 이 아니면 아무것도 바꾸지 않고 false. */
    fun attachUpload(assetId: UUID, key: TempKey): Boolean

    /** PENDING 이 아니면 아무것도 바꾸지 않고 false. */
    fun markReady(assetId: UUID): Boolean

    /** 권리 판정을 옮겨 적는다. 판정의 원본은 부르는 쪽에 있고 만료는 반영하지 않는다(ADR-044). */
    fun recordRights(assetId: UUID, status: RightsStatus)

    /** 마감에서 [grace] 가 지난 PENDING 을 EXPIRED 로 바꾸고 그 수를 돌려준다. */
    fun expireOverdue(grace: Duration): Int

    /** 임시 파일이 남았을 수 있는 asset. EXPIRED 와, 확정하고 [grace] 가 지난 READY 를 [limit] 개까지. */
    fun findUnpurged(grace: Duration, limit: Int): List<AssetLocation>

    fun markPurged(assetId: UUID)

    /** 다음 [findUnpurged] 에서 맨 뒤로 보낸다. */
    fun deferPurge(assetId: UUID)
}
