package foundry.domainlayer.job.application.service

import foundry.domainlayer.auth.application.service.LockedSessions
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.job.application.port.out.ProductionPauseStore
import foundry.domainlayer.job.application.port.out.kind
import foundry.domainlayer.job.domain.model.ProductionPause
import foundry.domainlayer.job.domain.model.ProductionPausePolicy
import foundry.global.audit.AuditEvent
import foundry.global.audit.AuditStore
import foundry.global.error.ActionNotAllowedException
import foundry.global.error.ResourceNotFoundException
import foundry.global.hash.stableHash
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.IdempotentRequests
import foundry.global.idempotency.RequestScope
import foundry.global.idempotency.StoredResponse
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

/** 감사 기록에 자유 입력이나 외부 오류 본문을 남기지 않는다. */
enum class PauseReason { MAINTENANCE, INCIDENT, COST_REVIEW, RIGHTS_REVIEW, RESOLVED }

@Service
class ProductionPauseAdmin(
    private val store: ProductionPauseStore,
    private val requests: IdempotentRequests,
    private val audit: AuditStore,
    private val sessions: LockedSessions,
) {
    fun policy(actor: Actor): ProductionPausePolicy {
        requireAdmin(actor)
        return ProductionPausePolicy(store.active())
    }

    @Transactional
    fun active(session: Session): Set<ProductionPause> {
        requireAdmin(session.actor)
        requireAdmin(sessions.requireActive(session).actor)
        return store.active()
    }

    @Transactional
    fun change(
        session: Session,
        scope: ProductionPause,
        paused: Boolean,
        reason: PauseReason,
        requestKey: String,
        traceId: String,
    ): Boolean {
        requireAdmin(session.actor)
        return change(sessions.requireActive(session).actor, scope, paused, reason, requestKey, traceId)
    }

    /** 최초 요청이 상태를 바꿨는지 반환한다. 재전송 시 현재 상태는 별도로 조회한다. */
    @Transactional
    fun change(
        actor: Actor,
        scope: ProductionPause,
        paused: Boolean,
        reason: PauseReason,
        requestKey: String,
        traceId: String,
    ): Boolean {
        requireAdmin(actor)
        val channelId = (scope as? ProductionPause.Channel)?.id
        val provider = (scope as? ProductionPause.Provider)?.code
        if (channelId != null && !store.holdChannel(channelId)) throw ResourceNotFoundException()
        val hash = stableHash("production-pause-v1", scope.kind, channelId?.toString().orEmpty(), provider.orEmpty(),
            paused.toString(), reason.name)
        val request = IdempotentRequest("changeProductionPause", requestKey, hash)
        return requests.run(RequestScope(actor.userId, channelId), request) {
            val transition = store.change(scope, paused)
            if (transition != null) {
                val details = buildMap {
                    put("scope", scope.kind)
                    put("reason", reason.name)
                    put("revision", transition.revision.toString())
                    if (provider != null) put("provider", provider)
                }
                audit.record(
                    AuditEvent(
                        actor.userId, channelId, if (paused) "PRODUCTION_PAUSED" else "PRODUCTION_RESUMED",
                        "PRODUCTION_PAUSE", transition.id, traceId, details,
                    ),
                )
            }
            StoredResponse(200, (transition != null).toString())
        }.body.toBooleanStrict()
    }

    fun requireAdmin(actor: Actor) {
        if (!actor.admin) throw ActionNotAllowedException()
    }
}
