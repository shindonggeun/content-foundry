package foundry.domainlayer.asset.application.service

import foundry.domainlayer.asset.application.port.out.AssetDeletionStore
import foundry.domainlayer.asset.application.port.out.AssetReference
import foundry.domainlayer.asset.application.port.out.AssetStore
import foundry.domainlayer.asset.domain.model.AssetStateConflictException
import foundry.domainlayer.asset.domain.model.AssetStatus
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.channel.domain.model.ChannelAction
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.storage.application.port.out.ObjectStorage
import foundry.domainlayer.storage.domain.model.StorageUnavailableException
import foundry.global.audit.AuditEvent
import foundry.global.audit.AuditStore
import foundry.global.error.ResourceNotFoundException
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.time.Duration
import java.util.UUID

class AssetInUseException(val references: Set<AssetReference>) : RuntimeException() {
    override val message: String = "사용 중이거나 보존 여부를 확인할 수 없는 파일입니다"
}

class AssetDeletionSettings(val enabled: Boolean)

@Service
@Profile("api")
class AssetDeletionService(
    private val assets: AssetStore,
    private val access: ChannelAccess,
    private val retention: AssetRetentionCheck,
    private val deletions: AssetDeletionStore,
    private val audit: AuditStore,
    private val storage: ObjectStorage,
    private val settings: AssetDeletionSettings,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun delete(actor: Actor, assetId: UUID, traceId: String) {
        val asset = assets.findByMember(assetId, actor.userId) ?: throw ResourceNotFoundException()
        access.require(actor, asset.channelId, ChannelAction.DELETE_ASSET)
        if (asset.status != AssetStatus.READY || asset.sourceMode != SourceMode.MANUAL_IMPORT) {
            throw AssetStateConflictException("확정한 수동 업로드만 삭제할 수 있습니다")
        }
        if (!settings.enabled || !storage.enabled) throw StorageUnavailableException("확정 에셋 삭제가 활성화되지 않았습니다")

        val report = retention.recheck(actor, asset.channelId, asset.id)
        access.require(actor, asset.channelId, ChannelAction.DELETE_ASSET)
        if (!report.eligibleForDeletion) throw AssetInUseException(report.references)

        check(deletions.removeReady(asset.channelId, asset.id, PURGE_GRACE))
        audit.record(AuditEvent(actor.userId, asset.channelId, "ASSET_DELETED", "ASSET", asset.id, traceId))
    }

    /** 키는 수동 업로드마다 유일하다. 삭제 뒤 응답이 끊겨도 같은 키를 다시 지울 수 있다. */
    fun purge() {
        if (!settings.enabled || !storage.enabled) return
        for (entry in deletions.due(50)) {
            try {
                storage.deleteUploads(entry.channelId, entry.assetId)
                storage.deleteFinal(entry.key)
                deletions.markPurged(entry.assetId)
            } catch (e: StorageUnavailableException) {
                log.warn("삭제한 에셋의 저장소 정리를 다음 주기로 미룹니다 assetId={}", entry.assetId, e)
                deletions.deferPurge(entry.assetId, Duration.ofMinutes(10))
            }
        }
    }
}
