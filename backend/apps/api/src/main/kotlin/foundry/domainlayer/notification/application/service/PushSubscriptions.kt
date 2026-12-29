package foundry.domainlayer.notification.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.notification.application.port.out.NewSubscription
import foundry.domainlayer.notification.application.port.out.PushKeys
import foundry.domainlayer.notification.application.port.out.PushStore
import foundry.domainlayer.notification.application.port.out.SubscriptionView
import foundry.domainlayer.notification.domain.model.PushEndpoints
import foundry.global.audit.AuditEvent
import foundry.global.audit.AuditStore
import foundry.global.error.ResourceNotFoundException
import foundry.global.error.UnprocessableRequestException
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** 형식을 확인한 등록 요청. 로그에 찍히지 않게 data class 로 두지 않는다. */
class SubscriptionRequest(
    val endpoint: String,
    val p256dh: String,
    val auth: String,
    /** 브라우저가 구독할 때 쓴 서버 공개 키. */
    val serverKey: String,
    val userAgent: String?,
)

/** [stale] 이면 지금 서버 키로 만든 구독이 아니라 푸시를 보내지 않는다. 기기에서 다시 구독해야 한다. */
class RegisteredDevice(val subscription: SubscriptionView, val stale: Boolean)

/** 푸시를 받을 기기. 세션이 아니라 사용자에 묶어, 로그아웃된 동안에도 받는다. */
@Service
@Profile("api")
class PushSubscriptions(private val push: PushStore, private val pushKeys: PushKeys, private val audit: AuditStore) {
    /** 푸시가 꺼져 있으면 null. */
    val serverKey: String? get() = pushKeys.serverKey

    fun list(actor: Actor): List<RegisteredDevice> = push.listByUser(actor.userId).map { it.toDevice() }

    /**
     * 같은 기기를 다시 등록하면 키만 바꾸고 ID 를 유지한다. 다른 사용자가 등록한 기기면 넘겨받아, 앞 사용자의 알림이 이 기기로 가지 않는다.
     * @throws UnprocessableRequestException 보낼 수 없는 구독이거나 기기가 너무 많다
     */
    @Transactional
    fun register(actor: Actor, request: SubscriptionRequest, traceId: String): RegisteredDevice {
        val keyId = requireSendable(request)
        val subscription = with(request) { NewSubscription(endpoint, p256dh, auth, keyId, userAgent) }
        // 구독 행보다 먼저 잠근다. 순서가 엇갈리면 같은 기기를 두고 서로 기다린다
        push.lockUser(actor.userId)
        // 같은 기기를 동시에 등록하면 진 쪽이 이긴 쪽의 행을 다시 읽는다
        val id = save(actor, subscription, traceId) ?: save(actor, subscription, traceId)
        checkNotNull(id) { "같은 기기의 등록이 계속 겹칩니다" }
        return push.listByUser(actor.userId).single { it.id == id }.toDevice()
    }

    /** @throws ResourceNotFoundException 없거나 다른 사용자의 구독이다 */
    @Transactional
    fun remove(actor: Actor, id: UUID, traceId: String) {
        if (!push.deleteOwned(actor.userId, id)) throw ResourceNotFoundException()
        record(actor, "PUSH_SUBSCRIPTION_REMOVED", id, traceId)
    }

    /** 이미 있는지 읽은 뒤 다른 요청이 먼저 넣었으면 null. */
    private fun save(actor: Actor, subscription: NewSubscription, traceId: String): UUID? {
        val owner = push.findByEndpointForUpdate(subscription.endpointHash)
        if (owner?.userId == actor.userId) {
            push.refresh(owner.id, subscription)
            return owner.id
        }
        if (push.countByUser(actor.userId) >= MAX_DEVICES) unprocessable("endpoint", "기기는 ${MAX_DEVICES}대까지 등록할 수 있습니다")
        if (owner != null) {
            push.delete(owner.id)
            // 앞 사용자는 이 구독 ID 의 등록 기록에 있다
            record(actor, "PUSH_SUBSCRIPTION_REMOVED", owner.id, traceId)
        }
        val id = UUID.randomUUID()
        if (!push.insert(id, actor.userId, subscription)) return null
        record(actor, "PUSH_SUBSCRIPTION_REGISTERED", id, traceId)
        return id
    }

    /** 구독에 함께 저장할 서버 키의 지문을 돌려준다. */
    private fun requireSendable(request: SubscriptionRequest): String {
        val serverKey = pushKeys.serverKey
        val reasons = buildMap {
            if (!PushEndpoints.allows(request.endpoint)) put("endpoint", "허용하지 않는 푸시 서비스입니다")
            if (!pushKeys.isUsable(request.p256dh)) put("p256dh", "P-256 공개 키가 아닙니다")
            if (serverKey == null) {
                put("applicationServerKey", "서버의 푸시가 꺼져 있습니다")
            } else if (request.serverKey != serverKey) {
                put("applicationServerKey", "지금 서버 키와 다릅니다. 다시 구독해야 합니다")
            }
        }
        if (reasons.isNotEmpty()) throw UnprocessableRequestException(reasons)
        return checkNotNull(pushKeys.serverKeyId)
    }

    private fun unprocessable(name: String, reason: String): Nothing =
        throw UnprocessableRequestException(mapOf(name to reason))

    private fun record(actor: Actor, action: String, id: UUID, traceId: String) =
        audit.record(AuditEvent(actor.userId, channelId = null, action, "PUSH_SUBSCRIPTION", id, traceId))

    private fun SubscriptionView.toDevice() =
        RegisteredDevice(this, stale = pushKeys.serverKeyId.let { it != null && it != vapidKeyId })

    private companion object {
        const val MAX_DEVICES = 10
    }
}
