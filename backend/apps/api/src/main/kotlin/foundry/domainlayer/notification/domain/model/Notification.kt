package foundry.domainlayer.notification.domain.model

import java.time.Duration
import java.time.Instant
import java.util.UUID

/** 제작 이벤트와 나눈 전용 토픽이다. 한쪽 소비자가 멈춰도 다른 쪽은 이어진다(ADR-043). */
const val NOTIFICATION_TOPIC = "workflow.notifications.v1"

/** consumer group 과 `inbox_events.consumer_role` 이 함께 쓴다. */
const val NOTIFICATION_ROLE = "notification-v1"
const val NOTIFICATION_EVENT = "NOTIFICATION_REQUESTED"

/** 일이 생긴 지 이 시간이 지나면 푸시로 보내지 않는다. 알림함에는 남는다. */
val PUSH_TTL: Duration = Duration.ofHours(24)

/** 눌렀을 때 열 대상의 종류. */
enum class SubjectType { NONE, CONTENT, JOB }

/**
 * 알림 종류. DB 의 CHECK 와 `contracts/openapi.yaml` 이 같은 목록을 쓴다.
 *
 * [text] 는 푸시 서비스와 잠금 화면을 거치므로 고정 문구만 쓰고, 콘텐츠 제목 같은 값을 넣지 않는다.
 * [accountWide] 면 채널 없이 보낼 수 있다.
 */
enum class NotificationKind(val text: String, val subjects: Set<SubjectType>, val accountWide: Boolean = false) {
    FIRST_REVIEW_READY("1차 확인을 기다리는 콘텐츠가 있습니다", setOf(SubjectType.CONTENT)),
    SECOND_REVIEW_READY("2차 확인을 기다리는 콘텐츠가 있습니다", setOf(SubjectType.CONTENT)),
    PRODUCTION_STOPPED("제작이 멈췄습니다. 확인이 필요합니다", SubjectType.entries.toSet()),
    RELOGIN_REQUIRED("외부 서비스에 다시 로그인해야 합니다", setOf(SubjectType.NONE), accountWide = true),
    QUOTA_OR_CREDIT("한도나 크레딧을 확인해야 합니다", setOf(SubjectType.NONE), accountWide = true),
    PUBLISHED("공개가 끝났습니다", setOf(SubjectType.CONTENT)),
}

/**
 * 알림 하나를 만들라는 요청. [eventId] 가 중복 키다.
 * [channelId] 가 null 이면 계정 단위이고 관리자만 받는다.
 */
class NotificationRequest(
    val eventId: UUID,
    val channelId: UUID?,
    val kind: NotificationKind,
    val subjectType: SubjectType,
    val subjectId: UUID?,
    val occurredAt: Instant,
) {
    init {
        require(channelId != null || kind.accountWide) { "$kind 알림은 채널이 필요합니다" }
        require(subjectType in kind.subjects) { "$kind 알림은 $subjectType 을 가리킬 수 없습니다" }
        require((subjectType == SubjectType.NONE) == (subjectId == null)) { "$subjectType 과 subjectId 가 맞지 않습니다" }
    }
}

/** 한 사용자가 보는 알림. [readAt] 은 그 사용자가 읽은 시각이다. */
class NotificationView(
    val id: UUID,
    val channelId: UUID?,
    val kind: NotificationKind,
    val subjectType: SubjectType,
    val subjectId: UUID?,
    val occurredAt: Instant,
    val createdAt: Instant,
    val readAt: Instant?,
)

/** 목록에서의 자리. 최근에 만든 것이 앞이고, 같은 시각은 ID 로 가른다. */
class NotificationPosition(val createdAt: Instant, val id: UUID)

/** 다시 와도 결과가 같은 요청을 넘긴 이유. `inbox_events.reason` 이고 뜻은 `docs/workflow-design.md` 에 있다. */
enum class IntakeIgnore {
    UNSUPPORTED_VERSION, ENVELOPE_INVALID, PAYLOAD_INVALID, UNKNOWN_KIND, CHANNEL_NOT_FOUND, STORE_REJECTED,
}

/** 구독 하나로 보내는 일의 상태. PENDING 에서만 바뀐다. */
enum class DeliveryStatus { PENDING, SENT, FAILED, SKIPPED, EXPIRED }
