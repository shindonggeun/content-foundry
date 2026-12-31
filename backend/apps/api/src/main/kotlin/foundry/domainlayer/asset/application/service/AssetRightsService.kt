package foundry.domainlayer.asset.application.service

import foundry.domainlayer.asset.application.port.out.AssetRightsStore
import foundry.domainlayer.asset.application.port.out.AssetStore
import foundry.domainlayer.asset.domain.model.AssetRightsDecision
import foundry.domainlayer.asset.domain.model.AssetStateConflictException
import foundry.domainlayer.asset.domain.model.CurrentAssetRights
import foundry.domainlayer.asset.domain.model.NewAssetRights
import foundry.domainlayer.asset.domain.model.problems
import foundry.domainlayer.asset.domain.model.takesRights
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.channel.domain.model.ChannelAction
import foundry.global.audit.AuditEvent
import foundry.global.audit.AuditStore
import foundry.global.error.ApprovalStaleException
import foundry.global.error.ResourceNotFoundException
import foundry.global.error.UnprocessableRequestException
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.IdempotentRequests
import foundry.global.idempotency.RequestScope
import foundry.global.idempotency.StoredResponse
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** 가져온 영상의 이용 권리를 사람이 확인한 기록(ADR-097). 이용 조건을 판단하지 않고 근거가 있는지만 본다. */
@Service
@Profile("api")
class AssetRightsService(
    private val access: ChannelAccess,
    private val requests: IdempotentRequests,
    private val assets: AssetStore,
    private val rights: AssetRightsStore,
    private val audit: AuditStore,
) {
    /** 확정하지 않았거나 권리를 기록하지 않는 파일도 읽는다. */
    fun get(actor: Actor, assetId: UUID): CurrentAssetRights {
        val asset = assets.findByMember(assetId, actor.userId) ?: throw ResourceNotFoundException()
        val last = rights.findLatest(asset.channelId, listOf(asset.id))[asset.id]
        return CurrentAssetRights(asset.id, last?.status ?: asset.rightsStatus, last)
    }

    /**
     * 권리 기록을 더한다. 거두기와 기한 연장도 새 기록이고, 마지막 기록만 유효하다.
     *
     * @throws AssetStateConflictException 가져와서 확정한 영상이 아니다
     * @throws ApprovalStaleException 확인하는 사이 다른 기록이 생겼다. 거두기는 경합에 밀려 `CLEARED` 로 남지 않게 언제나 받는다
     */
    @Transactional
    fun confirm(
        actor: Actor,
        assetId: UUID,
        reviewed: NewAssetRights,
        request: IdempotentRequest,
        traceId: String,
        respond: (CurrentAssetRights) -> StoredResponse,
    ): StoredResponse {
        val channelId = assets.findByMember(assetId, actor.userId)?.channelId ?: throw ResourceNotFoundException()
        access.require(actor, channelId, ChannelAction.CONFIRM_RIGHTS)
        return requests.run(RequestScope(actor.userId, channelId), request) {
            reviewed.problems().let { if (it.isNotEmpty()) throw UnprocessableRequestException(it) }
            val asset = assets.lock(channelId, assetId) ?: throw ResourceNotFoundException()
            // 같은 키의 앞 요청이나 위의 잠금을 기다리는 사이 권한이 회수됐으면 저장하지 않고 파일의 상태도 알리지 않는다
            access.require(actor, channelId, ChannelAction.CONFIRM_RIGHTS)
            if (!asset.takesRights) throw AssetStateConflictException("가져와서 확정한 영상에만 권리를 기록합니다")
            // 잠근 뒤 새 문장으로 읽어야 기다리는 동안 생긴 기록이 보인다
            val last = rights.findLatest(channelId, listOf(assetId))[assetId]
            if (reviewed.decision == AssetRightsDecision.CLEARED && last?.id != reviewed.lastRightsId) {
                throw ApprovalStaleException()
            }
            if (reviewed.evidenceAssetId?.let { rights.isEvidence(channelId, it) } == false) {
                unprocessable("evidenceAssetId", "이 채널에 가져와서 확정한 이미지가 아닙니다")
            }
            val saved = rights.append(asset, last, reviewed, actor.userId)
                ?: unprocessable("expiresAt", "지금보다 뒤여야 합니다")
            audit.record(
                AuditEvent(actor.userId, channelId, "ASSET_RIGHTS_RECORDED", "ASSET_RIGHTS", saved.id, traceId),
            )
            respond(CurrentAssetRights(assetId, saved.status, saved))
        }
    }

    private fun unprocessable(name: String, reason: String): Nothing =
        throw UnprocessableRequestException(mapOf(name to reason))
}
