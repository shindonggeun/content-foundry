package foundry.domainlayer.notification.application.service

import foundry.domainlayer.notification.application.port.out.NotificationStore
import foundry.domainlayer.notification.application.port.out.PushStore
import foundry.domainlayer.notification.domain.model.IntakeIgnore
import foundry.domainlayer.notification.domain.model.NotificationRequest
import foundry.domainlayer.notification.domain.model.PUSH_TTL
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** 알림을 한 번만 만들고 받을 기기마다 전송 행을 함께 커밋한다. 푸시가 실패해도 알림은 남는다. */
@Service
class NotificationIntake(private val notifications: NotificationStore, private val push: PushStore) {
    /**
     * Kafka 로 온 요청. [request] 와 [ignored] 중 하나만 있다. 호출자는 이 메서드가 돌아온 뒤에 offset 을 확정한다.
     * 넘겼으면 그 이유, 받았거나 이미 처리한 이벤트면 null 을 돌려준다.
     */
    @Transactional
    fun acceptEvent(eventId: UUID, request: NotificationRequest?, ignored: IntakeIgnore?): IntakeIgnore? {
        require((request == null) == (ignored != null)) { "요청과 이유 중 하나만 있어야 합니다" }
        val reason = when {
            request?.channelId != null && !notifications.channelExists(request.channelId) -> IntakeIgnore.CHANNEL_NOT_FOUND
            else -> ignored
        }
        if (!notifications.recordInbox(eventId, reason)) return null
        if (request != null && reason == null) store(request)
        return reason
    }

    /**
     * Kafka 를 거치지 않는 요청. 다른 기능은 [NotificationRequests.requestAccountWide] 를, 멈춘 제작은 [StopNotices] 를 거친다.
     * 같은 `eventId` 의 알림이 이미 있으면 false.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun accept(request: NotificationRequest): Boolean = store(request)

    /** 코드가 통과시켰지만 DB 가 거절한 이벤트. 기록하고 넘기지 않으면 같은 레코드에서 끝없이 재시도한다. */
    @Transactional
    fun recordRejected(eventId: UUID) {
        notifications.recordInbox(eventId, IntakeIgnore.STORE_REJECTED)
    }

    /** 중복은 inbox 가 아니라 알림의 `event_id` 가 막는다. inbox 는 정리될 수 있다. */
    private fun store(request: NotificationRequest): Boolean {
        val id = UUID.randomUUID()
        if (!notifications.insert(id, request)) return false
        push.fanOut(id, PUSH_TTL)
        return true
    }
}
