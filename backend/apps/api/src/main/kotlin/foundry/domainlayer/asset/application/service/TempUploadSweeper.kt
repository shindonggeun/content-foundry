package foundry.domainlayer.asset.application.service

import foundry.domainlayer.asset.application.port.out.AssetStore
import foundry.domainlayer.storage.application.port.out.ObjectStorage
import foundry.domainlayer.storage.domain.model.StorageUnavailableException
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Component

private const val BATCH = 50

/**
 * 기한이 지난 업로드를 만료시키고 남은 임시 파일을 지운다. 확정한 파일은 지우지 않는다.
 *
 * 삭제에 실패하면 그 asset 을 맨 뒤로 보내고 이번 주기를 끝낸다. 장애 때 시간 초과를 되풀이하지 않고, 계속 실패하는
 * 하나가 나머지를 막지도 않는다. 여러 프로세스가 함께 돌아도 결과가 같다.
 */
@Component
@Profile("api")
class TempUploadSweeper(private val assets: AssetStore, private val storage: ObjectStorage) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun sweep() {
        if (!storage.enabled) return
        val expired = assets.expireOverdue(PURGE_GRACE)
        if (expired > 0) log.info("기한이 지난 업로드 {}건을 만료시켰습니다", expired)
        for (upload in assets.findUnpurged(PURGE_GRACE, BATCH)) {
            try {
                storage.deleteUploads(upload.channelId, upload.assetId)
                assets.markPurged(upload.assetId)
            } catch (e: StorageUnavailableException) {
                log.warn("임시 파일을 지우지 못했습니다: {}", upload.assetId, e)
                assets.deferPurge(upload.assetId)
                return
            }
        }
    }
}
