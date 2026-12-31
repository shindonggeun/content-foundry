package foundry.domainlayer.job.application.service

import foundry.domainlayer.job.application.port.out.JobStore
import foundry.domainlayer.job.application.port.out.OutboxStore
import foundry.domainlayer.job.domain.model.Job
import foundry.domainlayer.job.domain.model.JobRevision
import foundry.domainlayer.job.domain.model.JobStatus
import foundry.domainlayer.job.domain.model.JobType
import foundry.domainlayer.job.domain.model.NewJob
import foundry.global.audit.AuditStore
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * 다른 도메인이 자기 변경과 같은 트랜잭션에서 작업을 접수한다. 채널 권한과 멱등 키는 부르는 쪽이 먼저 확인한다.
 *
 * 잠그는 순서는 콘텐츠, 작업, 제작 정지다. 콘텐츠를 잠갔으면 [cancelUnfinished] 를 [enqueue] 보다 먼저 부른다.
 *
 * [externalEffect] 는 테스트만 바꾼다. Spring 은 넣을 빈이 없으면 기본값을 쓴다.
 */
@Service
@Profile("api")
class JobIntake(
    private val jobs: JobStore,
    outbox: OutboxStore,
    audit: AuditStore,
    private val externalEffect: (JobType) -> Boolean = JobType::externalEffect,
) {
    private val changes = JobChanges(jobs, outbox, audit)

    /**
     * 작업을 넣고 감사를 남긴다. [after] 의 작업이 모두 성공했거나 비어 있으면 READY 이고 명령도 남긴다. 아니면
     * WAITING_DEPENDENCY 로 두고 orchestrator 가 연다. [after] 에 취소된 작업이 있으면
     * [JobStateConflictException] 이다. 실패한 작업은 받는다. 다시 실행해 성공하면 연다.
     *
     * 제작이 정지돼 있으면 [JobStateConflictException] 이고, 같은 업무 키의
     * 작업이 있으면 DB 의 유일 제약이 거절한다. 어느 쪽이든 부르는 쪽의 트랜잭션을 되돌린다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun enqueue(actorId: UUID, job: NewJob, after: Set<UUID> = emptySet()): Job = changes.enqueue(actorId, job, after)

    /** 작업의 지금 상태. 이 채널의 작업이 아니면 null. 잠그지 않으며 트랜잭션 밖에서도 부를 수 있다. */
    fun find(channelId: UUID, jobId: UUID): Job? = jobs.find(channelId, jobId)

    /** 주제에 아직 끝나지 않은 [type] 작업이 있다. 부르는 쪽이 주제를 잠그면 그 사이 새로 접수되지 않는다. */
    fun hasUnfinished(channelId: UUID, topicId: UUID, type: JobType): Boolean = jobs.hasUnfinished(channelId, topicId, type)

    /** 대본 승인 [target] 으로 만든 [type] 의 작업과 그 상태. 같은 일을 다시 접수하지 않으려고 본다. 잠그지 않는다. */
    fun statuses(channelId: UUID, type: JobType, target: JobRevision): Map<UUID, JobStatus> =
        jobs.findStatuses(channelId, type, target)

    /** revision 의 대본 승인 [approvalId] 로 만든 [type] 의 작업을 한 번에 읽는다. 순서는 정하지 않는다. 잠그지 않는다. */
    fun findByApproval(channelId: UUID, type: JobType, revisionId: UUID, approvalId: UUID): List<Job> =
        jobs.findByApproval(channelId, type, revisionId, approvalId)

    /** [jobIds] 의 작업이 기다리도록 접수한 앞 작업. 이미 끝난 것도 있다. 접수한 뒤에는 바뀌지 않는다. */
    fun dependencies(channelId: UUID, jobIds: Collection<UUID>): Set<UUID> = jobs.findDependencies(channelId, jobIds)

    /**
     * [jobIds] 가운데 실행 중에 취소했고 앞의 lease 가 끝나지 않은 것. 앞의 실행이 취소된 줄 모르고 요청을 보낼 수 있어, 같은 일을 새로
     * 접수하면 둘이 살 수 있다. lease 는 취소한 뒤 늘어나지 않아 최대 60초다.
     */
    fun cancelledButLeased(channelId: UUID, jobIds: Collection<UUID>): Set<UUID> = jobs.findCancelledButLeased(channelId, jobIds)

    /**
     * 새 작업으로 갈아 끼울 앞 작업을 취소하고, 취소한 것을 돌려준다. 끝났거나 이 채널의 것이 아닌 작업은 그대로 둔다.
     *
     * 외부 요청의 결과를 모르는 작업도 그대로 둔다. 외부 효과가 있는 RUNNING 과 NEEDS_RECONCILIATION 이고, 사람이 대조한다.
     *
     * 취소할 수 있는 상태의 행만 잠근다. 재시도는 FAILED 행을 잠근 채 부르는 쪽이 잠근 콘텐츠를 기다리므로, 그 행을
     * 기다리면 교착이 된다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun cancelUnfinished(actorId: UUID, channelId: UUID, jobIds: Collection<UUID>, traceId: String): List<Job> =
        // UUID.compareTo 는 부호를 따져 PostgreSQL 의 순서와 다르다
        jobIds.distinct().sortedBy { "$it" }.mapNotNull { jobId ->
            val type = jobs.find(channelId, jobId)?.type ?: return@mapNotNull null
            val stoppable = JobStatus.entries.filter { cancelled(it, externalEffect(type)) == JobStatus.CANCELLED }
            jobs.lock(jobId, stoppable)?.let { changes.cancel(actorId, jobId, it, JobStatus.CANCELLED, traceId) }
        }
}
