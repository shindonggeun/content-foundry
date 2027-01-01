package foundry.domainlayer.asset.domain.model

import foundry.domainlayer.provider.domain.model.SourceMode
import java.text.Normalizer
import java.time.Instant
import java.util.UUID

enum class AssetRightsDecision { CLEARED, NOT_PUBLISHABLE }

/** 가져온 영상의 권리를 사람이 확인한 기록 하나. 파일에서 [seq] 가 가장 큰 것이 유효하다(ADR-097). */
class AssetRights(
    val id: UUID,
    val seq: Int,
    val decision: AssetRightsDecision,
    /** 영상을 만든 도구. */
    val toolName: String?,
    val licenseName: String?,
    val source: String?,
    /** 설명란에 적어야 하는 문구. 표시 의무가 없으면 null. */
    val attributionText: String?,
    val evidenceAssetId: UUID?,
    /** 이 시각부터 만료다. 기한이 없으면 null. */
    val expiresAt: Instant?,
    val note: String?,
    val confirmedBy: UUID,
    val confirmedAt: Instant,
    /** 읽은 때의 DB 시각이나, 조회가 받은 더 늦은 시각으로 만료됐다. */
    val expired: Boolean,
) {
    /** 만료를 반영한 판정. */
    val status: RightsStatus get() = statusUnless(expired)

    /** `assets.rights_status` 에 옮길 값. 그 값만 보는 쪽은 만료를 모르므로 기한이 있으면 CLEARED 로 옮기지 않는다. */
    val fileStatus: RightsStatus get() = statusUnless(expiresAt != null)

    private fun statusUnless(reviewAgain: Boolean): RightsStatus = when (decision) {
        AssetRightsDecision.NOT_PUBLISHABLE -> RightsStatus.NOT_PUBLISHABLE
        AssetRightsDecision.CLEARED -> if (reviewAgain) RightsStatus.REVIEW_REQUIRED else RightsStatus.CLEARED
    }
}

/** [lastRightsId] 는 확인하면서 본 마지막 기록이고, 기록이 없었으면 null 이다. 거둘 때는 보지 않는다. */
class NewAssetRights(
    val decision: AssetRightsDecision,
    val toolName: String? = null,
    val licenseName: String? = null,
    val source: String? = null,
    val attributionText: String? = null,
    val evidenceAssetId: UUID? = null,
    val expiresAt: Instant? = null,
    val note: String? = null,
    val lastRightsId: UUID? = null,
)

/** 파일의 지금 권리. 확인한 기록이 없으면 [rights] 는 null 이고 [status] 는 파일에 적힌 값이다. */
class CurrentAssetRights(val assetId: UUID, val status: RightsStatus, val rights: AssetRights?)

enum class AssetRightsBlockReason { UNCONFIRMED, NOT_PUBLISHABLE, EXPIRED }

/** 공개를 막는 파일. [expiredAt] 은 [AssetRightsBlockReason.EXPIRED] 에만 있다. */
class AssetRightsBlocker(val assetId: UUID, val reason: AssetRightsBlockReason, val expiredAt: Instant?)

/**
 * [blockers] 는 파일마다 하나다. 나머지는 [blockers] 가 비어 있을 때만 쓰고, 물은 순서이며 겹치면 처음 것만 남긴다.
 * [attributions] 는 설명란에 적을 문구, [rightsRecordIds] 는 최종 영상 승인 해시에 넣을 권리 기록이다.
 */
class AssetRightsReport(
    val blockers: List<AssetRightsBlocker>,
    val attributions: List<String>,
    val rightsRecordIds: List<UUID>,
)

/** 권리를 기록하는 파일은 가져와서 확정한 영상뿐이다. 음악과 효과음은 등록한 트랙에 기록한다. */
val Asset.takesRights: Boolean
    get() = kind == AssetKind.VIDEO && sourceMode == SourceMode.MANUAL_IMPORT && status == AssetStatus.READY

/** 판정에 맞지 않는 필드와 그 이유. 문제가 없으면 비어 있다. */
fun NewAssetRights.problems(): Map<String, String> = buildMap {
    val cleared = decision == AssetRightsDecision.CLEARED
    fun check(name: String, value: Any?, required: Boolean = true) {
        if (!cleared && value != null) put(name, "CLEARED 에만 적습니다")
        if (cleared && value == null && required) put(name, "CLEARED 에 필요합니다")
    }
    check("toolName", toolName)
    check("licenseName", licenseName)
    check("source", source)
    check("evidenceAssetId", evidenceAssetId)
    check("attributionText", attributionText, required = false)
    check("expiresAt", expiresAt, required = false)
    // 같은 문구는 한 번만 적는다. 눈에 같은 글자가 다른 문구로 남지 않게 한다
    if (cleared && attributionText?.let { Normalizer.isNormalized(it, Normalizer.Form.NFC) } == false) {
        put("attributionText", "NFC 로 정규화한 글자여야 합니다")
    }
}

/** 쓸 수 없는 이유. 쓸 수 있으면 null. */
fun AssetRights?.blockReason(): AssetRightsBlockReason? = when {
    this == null -> AssetRightsBlockReason.UNCONFIRMED
    decision != AssetRightsDecision.CLEARED -> AssetRightsBlockReason.NOT_PUBLISHABLE
    expired -> AssetRightsBlockReason.EXPIRED
    else -> null
}

/** [latest] 는 파일마다 마지막 기록이다. 거기에 없는 파일은 확인하지 않은 것으로 막는다. */
fun checkAssetRights(assetIds: List<UUID>, latest: Map<UUID, AssetRights>): AssetRightsReport {
    val files = assetIds.distinct()
    val records = files.mapNotNull { latest[it] }
    return AssetRightsReport(
        blockers = files.mapNotNull { file ->
            // 만료 시각은 CLEARED 기록에만 있다
            latest[file].blockReason()?.let { AssetRightsBlocker(file, it, latest[file]?.expiresAt) }
        },
        attributions = records.mapNotNull { it.attributionText }.distinct(),
        rightsRecordIds = records.map { it.id },
    )
}
