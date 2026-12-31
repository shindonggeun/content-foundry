package foundry.domainlayer.asset.application.service

import foundry.domainlayer.asset.application.port.out.AssetReference
import foundry.domainlayer.asset.application.port.out.AssetReferenceReader
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.channel.domain.model.ChannelAction
import foundry.global.error.ResourceNotFoundException
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * 파일을 붙잡고 있는 곳. 비어 있으면 지울 수 있다. 사용처를 저장하는 표가 빠지지 않았는지는 `AssetReferenceCatalogPostgresTest` 가
 * 본다. 빠졌더라도 `assets` 행을 지울 때 외래 키가 거절한다.
 */
class AssetRetentionReport(found: List<AssetReference>) {
    val references: Set<AssetReference> = found.toSet()
    val eligibleForDeletion = references.isEmpty()
}

@Service
@Profile("api")
class AssetRetentionCheck(private val access: ChannelAccess, private val reader: AssetReferenceReader) {
    /** 권한과 사용처를 같은 스냅샷에서 읽는다. 이후의 연결 변경을 막지 않는다. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun inspect(actor: Actor, channelId: UUID, assetId: UUID): AssetRetentionReport {
        access.require(actor, channelId, ChannelAction.IMPORT_ASSET)
        return read(channelId, assetId)
    }

    /** 잠금 대기 중 커밋된 변경을 별도 문장으로 확인한다. 잠금은 호출자 트랜잭션에서 유지한다. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun recheck(actor: Actor, channelId: UUID, assetId: UUID): AssetRetentionReport {
        access.require(actor, channelId, ChannelAction.IMPORT_ASSET)
        if (!reader.lockReady(channelId, assetId)) throw ResourceNotFoundException()
        access.require(actor, channelId, ChannelAction.IMPORT_ASSET)
        return read(channelId, assetId)
    }

    private fun read(channelId: UUID, assetId: UUID): AssetRetentionReport {
        val found = reader.findReadyReferences(channelId, assetId) ?: throw ResourceNotFoundException()
        return AssetRetentionReport(found)
    }
}
