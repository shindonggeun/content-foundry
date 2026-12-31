package foundry.domainlayer.notification.application.service

import foundry.domainlayer.job.domain.model.AutoPauseRule
import foundry.domainlayer.notification.application.port.out.NotificationStore
import foundry.domainlayer.notification.domain.model.NotificationKind
import foundry.domainlayer.notification.domain.model.NotificationRequest
import foundry.domainlayer.notification.domain.model.PUSH_TTL
import foundry.domainlayer.notification.domain.model.SubjectType
import foundry.global.error.kinds
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionOperations
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** 마지막으로 멈춘 뒤 이만큼 더 멈추지 않으면 알린다. 한 콘텐츠의 작업은 같은 원인으로 잇달아 멈춘다. */
private val QUIET = Duration.ofSeconds(60)

/** 계속 멈추고 있어도 처음 멈춘 지 이만큼 지나면 알린다. */
private val MAX_WAIT = Duration.ofMinutes(5)

/**
 * 커밋된 상태를 읽어 멈춘 제작과 스스로 정지한 채널을 알린다. 작업을 끝내는 트랜잭션은 알림을 모른다(ADR-101).
 *
 * 여러 프로세스가 함께 불러도 같은 멈춤은 같은 `eventId` 가 되어 한 건만 남는다. 적지 못한 것은 다음 주기에 다시 찾는다.
 * 푸시가 나갈 수 있는 [PUSH_TTL] 안에 멈춘 것만 본다.
 */
@Service
@Profile("orchestrator")
class StopNotices(
    private val notifications: NotificationStore,
    private val intake: NotificationIntake,
    private val transactions: TransactionOperations,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun scan() {
        orLog("멈춘 콘텐츠를 찾지 못했습니다") {
            notifications.findStoppedContents(
                AutoPauseRule.WINDOW, PUSH_TTL, AutoPauseRule.HUMAN_CAUSED_ERRORS, QUIET, MAX_WAIT,
            ).forEach {
                // 앞 알림마다 다음 알림이 하나뿐이다
                val key = "production-stopped:${it.contentId}:${it.previousId ?: "first"}"
                notify(key, it.channelId, SubjectType.CONTENT, it.contentId, it.stoppedAt)
            }
        }
        orLog("스스로 정지한 채널을 찾지 못했습니다") {
            notifications.findAutoPausedChannels(PUSH_TTL).forEach {
                notify("production-auto-paused:${it.stateId}:${it.revision}", it.channelId, SubjectType.NONE, null, it.pausedAt)
            }
        }
    }

    /** 하나를 적지 못해도 나머지는 이어 간다. */
    private fun notify(key: String, channelId: UUID, subject: SubjectType, subjectId: UUID?, occurredAt: Instant) =
        orLog("멈춘 제작을 알리지 못했습니다 channelId=$channelId subjectId=$subjectId") {
            val eventId = UUID.nameUUIDFromBytes(key.toByteArray())
            val request = NotificationRequest(eventId, channelId, NotificationKind.PRODUCTION_STOPPED, subject, subjectId, occurredAt)
            if (transactions.execute { intake.accept(request) } == true) {
                log.info("멈춘 제작을 알렸습니다 eventId={} channelId={} subject={} subjectId={}", eventId, channelId, subject, subjectId)
            }
        }

    private fun orLog(message: String, action: () -> Unit) {
        try {
            action()
        } catch (failure: RuntimeException) {
            log.warn("{}. 다음 주기에 다시 합니다 cause={}", message, failure.kinds())
        }
    }
}
