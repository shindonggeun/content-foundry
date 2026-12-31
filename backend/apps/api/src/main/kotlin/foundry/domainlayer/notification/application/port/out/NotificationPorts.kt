package foundry.domainlayer.notification.application.port.out

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.notification.domain.model.DeliveryStatus
import foundry.domainlayer.notification.domain.model.IntakeIgnore
import foundry.domainlayer.notification.domain.model.NotificationKind
import foundry.domainlayer.notification.domain.model.NotificationPosition
import foundry.domainlayer.notification.domain.model.NotificationRequest
import foundry.domainlayer.notification.domain.model.NotificationView
import foundry.domainlayer.notification.domain.model.QuietHours
import foundry.global.hash.sha256Hex
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * 앞 알림 뒤에 제작이 멈춘 콘텐츠.
 *
 * @param previousId 이 콘텐츠의 마지막 `PRODUCTION_STOPPED` 알림. 알린 적이 없으면 null
 * @param stoppedAt 앞 알림 뒤에 멈춘 작업 가운데 가장 최근 것이 멈춘 시각
 */
class StoppedContent(val channelId: UUID, val contentId: UUID, val previousId: UUID?, val stoppedAt: Instant)

/** 스스로 정지해 지금도 멈춰 있는 채널. [revision] 은 정지 상태 [stateId] 를 바꿀 때마다 오른다. */
class AutoPausedChannel(val channelId: UUID, val stateId: UUID, val revision: Long, val pausedAt: Instant)

/** 알림함, 읽음, 사용자별 설정. 볼 수 있는지는 조회할 때의 채널 멤버십으로 정한다. */
interface NotificationStore {
    fun channelExists(channelId: UUID): Boolean

    /** 알림 소비자의 inbox 에 적는다. [ignored] 가 null 이면 수락이다. 이미 처리한 이벤트면 false. */
    fun recordInbox(eventId: UUID, ignored: IntakeIgnore?): Boolean

    /** 같은 `eventId` 의 알림이 이미 있으면 넣지 않고 false. */
    fun insert(id: UUID, request: NotificationRequest): Boolean

    /** [before] 다음부터 [limit] 개까지. null 이면 처음부터다. */
    fun list(viewer: Actor, before: NotificationPosition?, limit: Int): List<NotificationView>

    /** 없거나 볼 수 없으면 null. 이미 읽었으면 읽은 시각을 바꾸지 않는다. */
    fun markRead(viewer: Actor, id: UUID): NotificationView?

    fun mutedKinds(userId: UUID): Set<NotificationKind>

    fun mute(userId: UUID, kind: NotificationKind)

    fun unmute(userId: UUID, kind: NotificationKind)

    fun quietHours(userId: UUID): QuietHours?

    fun saveQuietHours(userId: UUID, hours: QuietHours)

    fun clearQuietHours(userId: UUID)

    /** 만든 지 [age] 가 지난 알림을 오래된 것부터 지운다. 읽음과 전송 행도 함께 지워진다. */
    fun purgeOlderThan(age: Duration, limit: Int): Int

    /**
     * 알릴 차례가 된 콘텐츠. 접수한 지 [acceptedWithin], 멈춘 지 [stoppedWithin] 안의 작업만 본다. 앞 알림 뒤에 멈춘 것 가운데
     * 가장 최근 것이 [quiet], 가장 오래된 것이 [maxWait] 를 지났을 때 나온다. 잠그지 않는다.
     */
    fun findStoppedContents(
        acceptedWithin: Duration, stoppedWithin: Duration, ignoredErrors: Set<String>, quiet: Duration, maxWait: Duration,
    ): List<StoppedContent>

    /** 정지한 지 [within] 안이다. 이미 알린 정지도 나온다. 잠그지 않는다. */
    fun findAutoPausedChannels(within: Duration): List<AutoPausedChannel>
}

class SubscriptionOwner(val id: UUID, val userId: UUID)

/** [endpoint] 는 그 자체가 보낼 권한이고 [auth] 는 비밀값이다. 로그에 찍히지 않게 data class 로 두지 않는다. */
class NewSubscription(
    val endpoint: String,
    val p256dh: String,
    val auth: String,
    val vapidKeyId: String,
    val userAgent: String?,
) {
    val endpointHash = sha256Hex(endpoint.toByteArray())
}

/** 기기 목록의 한 줄. */
class SubscriptionView(val id: UUID, val userAgent: String?, val createdAt: Instant, val vapidKeyId: String)

/** 보낼 곳. [NewSubscription] 과 같은 이유로 data class 로 두지 않는다. */
class PushTarget(val endpoint: String, val p256dh: String, val auth: String)

/**
 * 잡은 전송 하나와 그 순간의 판정 재료. [now] 는 DB 시각이고, [attempt] 는 이번 시도를 포함한다.
 * 결과는 [token] 이 그대로일 때만 적을 수 있다.
 */
class ClaimedDelivery(
    val notificationId: UUID,
    val subscriptionId: UUID,
    val token: UUID,
    val attempt: Int,
    val now: Instant,
    val expiresAt: Instant,
    /** 이 코드가 모르는 종류면 null. 종류를 더한 버전에서 되돌렸거나 두 버전이 함께 돌 때 생긴다. */
    val kind: NotificationKind?,
    val target: PushTarget,
    val vapidKeyId: String,
    val userEnabled: Boolean,
    /** 채널 알림은 지금 그 채널의 멤버인지, 계정 단위 알림은 관리자인지. */
    val permitted: Boolean,
    val muted: Boolean,
    val quietHours: QuietHours?,
)

/** 기기 구독과, 구독마다 하나씩 나가는 전송. */
interface PushStore {
    /** 같은 사용자의 등록을 한 줄로 세운다. 기기 수를 세기 전에 부른다. */
    fun lockUser(userId: UUID)

    /** 행을 잠근다. 등록 트랜잭션 안에서 부른다. */
    fun findByEndpointForUpdate(endpointHash: String): SubscriptionOwner?

    fun countByUser(userId: UUID): Int

    /** 같은 주소가 그 사이 등록됐으면 넣지 않고 false. */
    fun insert(id: UUID, userId: UUID, subscription: NewSubscription): Boolean

    fun refresh(id: UUID, subscription: NewSubscription)

    /** 전송 행도 함께 지워진다. */
    fun delete(id: UUID): Boolean

    /** 다른 사용자의 구독이거나 없으면 false. */
    fun deleteOwned(userId: UUID, id: UUID): Boolean

    /** 최근에 등록한 것부터. */
    fun listByUser(userId: UUID): List<SubscriptionView>

    /** 받을 사람의 구독마다 전송 행을 만든다. 일이 생긴 지 [ttl] 이 지나면 보내지 않는다. */
    fun fanOut(notificationId: UUID, ttl: Duration)

    /** 보낼 때가 된 전송 하나를 [ttl] 동안 [token] 으로 잡고 시도 횟수를 올린다. 다른 프로세스가 잡은 행은 건너뛴다. */
    fun claimNext(token: UUID, ttl: Duration): ClaimedDelivery?

    // 아래 넷은 그 사이 다른 프로세스가 행을 다시 잡았거나 행이 지워졌으면 아무것도 바꾸지 않고 false 다

    fun markSent(claim: ClaimedDelivery): Boolean

    /** 보내지 않고 끝낸다. */
    fun finish(claim: ClaimedDelivery, status: DeliveryStatus, error: String): Boolean

    fun retryLater(claim: ClaimedDelivery, delay: Duration, error: String): Boolean

    /** 조용한 시간이 끝날 때로 미룬다. 보내지 않았으므로 시도 횟수를 되돌린다. */
    fun deferUntil(claim: ClaimedDelivery, until: Instant): Boolean
}

/** 기기로 보내는 본문. 필드 이름이 그대로 JSON 키이고 형식은 `contracts/push-message-v1.schema.json` 이다. */
class PushMessage(val id: UUID, val kind: NotificationKind) {
    val v = 1
    val title = "Content Foundry"
    val body = kind.text
    val url = "/notifications/$id"
    val tag = id.toString()
}

fun interface PushGateway {
    /** 트랜잭션 밖에서 부른다. 정한 시간 안에 반드시 돌아온다. */
    fun send(target: PushTarget, message: PushMessage, ttl: Duration): PushOutcome
}

/** `code` 는 `push_deliveries.last_error` 에 그대로 적는다. */
sealed interface PushOutcome {
    data object Delivered : PushOutcome

    /** 구독이 끝났다. 다시 살아나지 않는다. */
    data object Gone : PushOutcome

    /** 다시 보내도 같은 결과다. */
    class Rejected(val code: String) : PushOutcome

    /** 잠시 뒤 다시 보낸다. 받았는지 모르는 경우도 여기에 든다(ADR-043). */
    class Retry(val code: String, val after: Duration?) : PushOutcome
}

/** 브라우저가 구독할 때 쓰는 서버의 공개 키. 푸시가 꺼져 있으면 둘 다 null 이다. */
interface PushKeys {
    /** base64url 로 적은 VAPID 공개 키. */
    val serverKey: String?

    /** [serverKey] 의 지문. */
    val serverKeyId: String?

    /** 기기의 공개 키로 암호화할 수 있는지. 형식만 맞고 곡선 밖에 있는 점은 보낼 때에야 실패한다. */
    fun isUsable(p256dh: String): Boolean
}
