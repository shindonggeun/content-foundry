package foundry.domainlayer.notification.application.service

import foundry.domainlayer.job.application.port.out.OutboxStore
import foundry.domainlayer.job.domain.model.EventEnvelope
import foundry.domainlayer.notification.domain.model.NOTIFICATION_EVENT
import foundry.domainlayer.notification.domain.model.NOTIFICATION_TOPIC
import foundry.domainlayer.notification.domain.model.NotificationKind
import foundry.domainlayer.notification.domain.model.NotificationRequest
import foundry.domainlayer.notification.domain.model.SubjectType
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.util.UUID

/** 다른 기능이 알림을 요청하는 입구. 알릴 일을 만든 변경과 같은 트랜잭션에서 부른다. */
@Service
class NotificationRequests(private val outbox: OutboxStore, private val intake: NotificationIntake) {
    /** 채널의 멤버에게 알린다. 돌려준 eventId 가 알림의 중복 키다. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun request(
        channelId: UUID,
        kind: NotificationKind,
        subjectType: SubjectType,
        subjectId: UUID?,
        traceId: String,
    ): UUID {
        val request = NotificationRequest(UUID.randomUUID(), channelId, kind, subjectType, subjectId, Instant.now())
        outbox.append(NOTIFICATION_TOPIC, channelId.toString(), notificationEnvelope(channelId, request, traceId))
        return request.eventId
    }

    /**
     * 채널에 속하지 않는 일을 관리자에게 알린다. 봉투에는 채널이 있어야 하므로 Kafka 를 거치지 않는다.
     *
     * 같은 일이면 같은 [eventId] 를 넘긴다. 다시 부를 때마다 새로 만들면 알림도 그만큼 생긴다.
     * 이미 알린 일이면 false.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun requestAccountWide(eventId: UUID, kind: NotificationKind): Boolean = intake.accept(
        NotificationRequest(eventId, channelId = null, kind, SubjectType.NONE, subjectId = null, Instant.now()),
    )
}

/** 작업 ID 는 봉투가 아니라 payload 에만 적는다. 봉투에 적으면 outbox 가 작업의 실행 이벤트로 보고 세대와 유일성을 검사한다. */
internal fun notificationEnvelope(channelId: UUID, request: NotificationRequest, traceId: String) = EventEnvelope(
    eventId = request.eventId,
    eventType = NOTIFICATION_EVENT,
    occurredAt = request.occurredAt,
    traceId = traceId,
    channelId = channelId,
    aggregateType = "CHANNEL",
    aggregateId = channelId,
    subjectVersion = 0,
    jobId = null,
    dispatchGeneration = null,
    payload = mapOf("kind" to request.kind, "subjectType" to request.subjectType, "subjectId" to request.subjectId),
)
