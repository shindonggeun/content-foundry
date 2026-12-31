package foundry.domainlayer.job.application.service

import foundry.domainlayer.job.application.port.out.AutoPauseCauses
import foundry.domainlayer.job.application.port.out.ProductionPauseStore
import foundry.domainlayer.job.application.port.out.kind
import foundry.domainlayer.job.domain.model.AutoPauseCause
import foundry.domainlayer.job.domain.model.ProductionPause
import foundry.global.audit.AuditEvent
import foundry.global.audit.AuditStore
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * 같은 오류가 이어지거나 결과를 모르는 작업이 쌓인 채널의 자동 제작을 정지한다. 재개는 관리자만 한다.
 *
 * 실패를 적는 트랜잭션에서 부르지 않는다. 그 트랜잭션은 작업을 잠그고 있어 접수와 교착할 수 있고, 긴 제출을 기다리다
 * 되돌아가면 확정된 실패가 결과 불명으로 바뀐다.
 */
@Transactional
class AutoPause(
    private val causes: AutoPauseCauses,
    private val pauses: ProductionPauseStore,
    private val audit: AuditStore,
) {
    fun findCauses(): List<AutoPauseCause> = causes.findAll()

    /**
     * 정지한 근거를 돌려준다. 그 사이 다른 프로세스나 사람이 정지했거나, 정지했다가 재개해 셀 것이 남지 않았으면 null.
     * 보내고 있는 외부 요청이 끝날 때까지 기다린다.
     */
    fun pause(channelId: UUID): AutoPauseCause? {
        val scope = ProductionPause.Channel(channelId)
        if (!pauses.holdChannel(channelId)) return null
        pauses.lockChange(scope)
        // 잠금을 기다린 동안 커밋된 정지와 재개까지 보도록 다시 읽는다
        val cause = causes.find(channelId) ?: return null
        val transition = pauses.change(scope, paused = true) ?: return null
        val details = buildMap {
            put("scope", scope.kind)
            put("reason", cause.reason.name)
            put("revision", "${transition.revision}")
            put("jobs", "${cause.jobs}")
            cause.jobType?.let { put("jobType", it) }
            cause.errorCode?.let { put("errorCode", it) }
        }
        audit.record(
            AuditEvent(actorId = null, channelId, "PRODUCTION_PAUSED", "PRODUCTION_PAUSE", transition.id, "${UUID.randomUUID()}", details),
        )
        return cause
    }
}
