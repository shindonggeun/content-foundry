package foundry.domainlayer.asset.application.service

import java.time.Duration
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/** 동시에 옮길 수 있는 파일 수에 닿았다. 저장소 장애는 아니다. */
class TransferLimitExceededException : RuntimeException("동시 전송 한도에 닿았습니다")

/** 접수한 뒤 올리고 확정할 때까지의 기한. */
val UPLOAD_TTL: Duration = Duration.ofHours(24)

/**
 * 마감이나 확정에서 이만큼 지나야 임시 파일을 지운다. [UPLOAD_TIMEOUT] 과 [COMPLETE_TIMEOUT] 보다 길어야
 * 마감 직전에 시작한 요청이 정리와 겹치지 않는다.
 */
val PURGE_GRACE: Duration = Duration.ofHours(1)

val UPLOAD_TIMEOUT: Duration = Duration.ofMinutes(30)

val COMPLETE_TIMEOUT: Duration = Duration.ofMinutes(10)

/** 더 걸리면 연결을 끊는다. 브라우저는 남은 구간을 다시 요청하고, 그때 권한을 다시 확인받는다. */
val DOWNLOAD_TIMEOUT: Duration = Duration.ofMinutes(30)

/** 한 프로세스가 동시에 중계하는 파일 수와 한 번의 제한 시간. 수를 넘으면 [TransferLimitExceededException] 이다. */
class TransferLimits(val uploadTime: Duration = UPLOAD_TIMEOUT, val downloadTime: Duration = DOWNLOAD_TIMEOUT) {
    private val uploads = Semaphore(2)
    private val completions = Semaphore(1)
    private val downloads = Semaphore(16)

    fun <T> upload(block: () -> T): T = uploads.limit(Duration.ZERO, block)

    fun <T> complete(block: () -> T): T = completions.limit(Duration.ZERO, block)

    /** 구간을 옮길 때마다 새 요청이 오므로 앞 요청이 끝나기를 잠깐 기다린다. */
    fun <T> download(block: () -> T): T = downloads.limit(Duration.ofSeconds(2), block)

    private fun <T> Semaphore.limit(wait: Duration, block: () -> T): T {
        if (!tryAcquire(wait.toMillis(), TimeUnit.MILLISECONDS)) {
            throw TransferLimitExceededException()
        }
        try {
            return block()
        } finally {
            release()
        }
    }
}
