package foundry.application.asset

import foundry.application.storage.ObjectStorage
import foundry.application.storage.StorageUnavailableException
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Profile
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.util.concurrent.TimeUnit

private const val BATCH = 50

/**
 * 기한이 지난 업로드를 만료시키고 남은 임시 파일을 지운다. 확정한 파일은 지우지 않는다.
 *
 * 삭제에 실패한 asset 은 표시하지 않으므로 다음 주기에 다시 지운다. 여러 프로세스가 함께 돌아도 결과가 같다.
 */
@Component
@Profile("api")
class TempUploadSweeper(private val assets: AssetStore, private val storage: ObjectStorage) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(initialDelay = 10, fixedDelay = 10, timeUnit = TimeUnit.MINUTES)
    fun sweep() {
        if (!storage.enabled) return
        val expired = assets.expireOverdue(PURGE_GRACE)
        if (expired > 0) log.info("기한이 지난 업로드 {}건을 만료시켰습니다", expired)
        assets.findUnpurged(PURGE_GRACE, BATCH).forEach {
            try {
                storage.deleteUploads(it.channelId, it.assetId)
                assets.markPurged(it.assetId)
            } catch (e: StorageUnavailableException) {
                log.warn("임시 파일을 지우지 못했습니다: {}", it.assetId, e)
            }
        }
    }
}
