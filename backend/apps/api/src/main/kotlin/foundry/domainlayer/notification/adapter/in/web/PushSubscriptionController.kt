package foundry.domainlayer.notification.adapter.`in`.web

import foundry.domainlayer.auth.adapter.`in`.web.ClientAddress
import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.notification.application.service.PushSubscriptions
import foundry.domainlayer.notification.application.service.RegisteredDevice
import foundry.domainlayer.notification.application.service.SubscriptionRequest
import foundry.domainlayer.notification.domain.model.PushEndpoints
import foundry.global.web.TextField
import foundry.global.web.parseUuid
import foundry.global.web.readTextFields
import foundry.global.web.traceId
import jakarta.servlet.http.HttpServletRequest
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.time.Instant
import java.util.UUID

private const val PATH = "/api/v1/push-subscriptions"
private val PUBLIC_KEY_FORMAT = Regex("[A-Za-z0-9_-]{87}")
private val ENDPOINT = TextField("endpoint", 1..PushEndpoints.MAX_LENGTH, PushEndpoints.FORMAT)
private val P256DH = TextField("p256dh", 87..87, PUBLIC_KEY_FORMAT)
private val AUTH = TextField("auth", 22..22, Regex("[A-Za-z0-9_-]{22}"))
private val SERVER_KEY = TextField("applicationServerKey", 87..87, PUBLIC_KEY_FORMAT)

/** 주소와 키는 보낼 권한이라 응답에 넣지 않는다. */
class PushSubscriptionResponse(
    val subscriptionId: UUID,
    val userAgent: String?,
    val createdAt: Instant,
    val stale: Boolean,
)

/** [applicationServerKey] 가 null 이면 서버의 푸시가 꺼져 있다. */
class PushSubscriptionListResponse(val applicationServerKey: String?, val items: List<PushSubscriptionResponse>)

/** 호출자가 푸시를 받을 기기. */
@RestController
@Profile("api")
class PushSubscriptionController(private val subscriptions: PushSubscriptions, private val clientAddress: ClientAddress) {
    @GetMapping(PATH)
    fun list(@AuthenticationPrincipal session: Session) =
        PushSubscriptionListResponse(subscriptions.serverKey, subscriptions.list(session.actor).map { it.toResponse() })

    @PutMapping(PATH, consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun register(@AuthenticationPrincipal session: Session, request: HttpServletRequest): PushSubscriptionResponse {
        val body = request.readTextFields(ENDPOINT, P256DH, AUTH, SERVER_KEY)
        val subscription = SubscriptionRequest(
            endpoint = body.getValue("endpoint"),
            p256dh = body.getValue("p256dh"),
            auth = body.getValue("auth"),
            serverKey = body.getValue("applicationServerKey"),
            userAgent = clientAddress.clientOf(request).userAgent,
        )
        return subscriptions.register(session.actor, subscription, request.traceId).toResponse()
    }

    @DeleteMapping("$PATH/{subscriptionId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun remove(
        @AuthenticationPrincipal session: Session,
        @PathVariable subscriptionId: String,
        request: HttpServletRequest,
    ) = subscriptions.remove(session.actor, parseUuid("subscriptionId", subscriptionId), request.traceId)

    private fun RegisteredDevice.toResponse() =
        with(subscription) { PushSubscriptionResponse(id, userAgent, createdAt, stale) }
}
