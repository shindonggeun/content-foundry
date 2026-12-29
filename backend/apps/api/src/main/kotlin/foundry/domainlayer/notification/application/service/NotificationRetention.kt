package foundry.domainlayer.notification.application.service

import foundry.domainlayer.notification.application.port.out.NotificationStore
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Service
import java.time.Duration

/** Kafka 가 같은 이벤트를 다시 줄 수 있는 7일보다 충분히 길다. */
private val RETENTION = Duration.ofDays(90)
private const val BATCH = 1_000

/** 오래된 알림을 지운다. 여러 프로세스가 함께 불러도 결과가 같다. */
@Service
@Profile("orchestrator")
class NotificationRetention(private val notifications: NotificationStore) {
    /** 한 번에 [BATCH] 개까지 지운다. 남은 것은 다음에 지운다. */
    fun purge() {
        notifications.purgeOlderThan(RETENTION, BATCH)
    }
}
