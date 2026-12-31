package foundry.domainlayer.job.application.service

import foundry.domainlayer.content.application.service.ScriptApprovals
import foundry.domainlayer.job.application.port.out.InboxStore
import foundry.domainlayer.job.application.port.out.JobStore
import foundry.domainlayer.job.application.port.out.ProductionPauseStore
import foundry.domainlayer.job.domain.model.AcceptResult
import foundry.domainlayer.job.domain.model.AcceptedJob
import foundry.domainlayer.job.domain.model.IgnoreReason
import foundry.domainlayer.job.domain.model.Job
import foundry.domainlayer.job.domain.model.JobCommand
import foundry.domainlayer.job.domain.model.JobStatus
import foundry.domainlayer.job.domain.model.LockedJob
import foundry.domainlayer.job.domain.model.NewJob
import foundry.domainlayer.job.domain.model.ProductionPause
import foundry.domainlayer.job.domain.model.ProductionPausePolicy
import foundry.domainlayer.job.domain.model.ProductionStep
import org.springframework.context.annotation.Primary
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.Duration
import java.util.UUID

/** 수동·예약 접수와 worker가 같은 저장소를 사용한다. 기존 작업의 조회·종료·회수는 정지로 막지 않는다. */
@Primary
@Service
internal class PauseAwareJobStore(
    private val delegate: JobStore,
    private val pauses: ProductionPauseStore,
) : JobStore by delegate {
    override fun insertReady(job: NewJob): Job {
        pauses.lockStart(job.channelId).requireJobStart(job.channelId)
        return delegate.insertReady(job)
    }

    override fun insertAfter(job: NewJob, dependencies: Set<UUID>): Job {
        pauses.lockStart(job.channelId).requireJobStart(job.channelId)
        return delegate.insertAfter(job, dependencies)
    }

    override fun startAttempt(
        jobId: UUID, generation: Int, workerId: String, leaseTtl: Duration, commandEventId: UUID,
    ): AcceptedJob {
        // 유효성 판정과 중복 검사를 통과한 명령만 여기 온다. 정지면 inbox까지 롤백해 ACK 없이 다시 받는다.
        val channelId = checkNotNull(delegate.lock(jobId)).channelId
        pauses.lockStart(channelId).requireJobStart(channelId)
        return delegate.startAttempt(jobId, generation, workerId, leaseTtl, commandEventId)
    }
}

/** 접수할 때 이미 공급사를 아는 작업이 넣기 전에 부른다. [PauseAwareJobStore] 는 공급사를 모른다. */
@Service
internal class JobStartGate(private val pauses: ProductionPauseStore) {
    /** @throws JobStateConflictException 전체, 채널, 공급사 중 하나라도 정지했다 */
    @Transactional(propagation = Propagation.MANDATORY)
    fun require(channelId: UUID, provider: String) =
        pauses.lockStart(channelId).requireJobStart(channelId, ProductionPause.Provider(provider))
}

/** [provider] 는 시작할 때 이미 정한 작업만 준다. 실제로 부르는 공급사는 제출 직전에 별도로 검사한다. */
internal fun ProductionPausePolicy.requireJobStart(channelId: UUID, provider: ProductionPause.Provider? = null) {
    if (blockers(channelId, ProductionStep.Start(provider)).isNotEmpty()) throw JobStateConflictException()
}

/** 명령의 수락. inbox, lease, attempt 를 함께 커밋한다. 호출자는 이 메서드가 돌아온 뒤에 offset 을 확정한다. */
@Transactional
class JobAcceptance(
    private val jobs: JobStore,
    private val inbox: InboxStore,
    private val approvals: ScriptApprovals,
    private val workerId: String,
    private val leaseTtl: Duration,
) {
    /** 예외가 나면 아무것도 남지 않으므로 같은 명령을 다시 처리한다. */
    fun accept(command: JobCommand): AcceptResult {
        val job = jobs.lock(command.jobId)
        val ignored = decide(command, job) { channelId, revisionId -> approvals.findEffective(channelId, revisionId)?.id }
        // 무시로 기록하면 때가 돼도 실행되지 않는다
        check(ignored != null || job?.due == true) { "next_run_at 보다 먼저 온 명령입니다" }
        if (!inbox.record(command.type.consumerRole, command.eventId, ignored?.name)) return AcceptResult.Duplicate
        if (ignored == IgnoreReason.APPROVAL_STALE) {
            jobs.stop(command.jobId, JobStatus.READY, JobStatus.BLOCKED, ignored.name)
        }
        if (ignored != null) return AcceptResult.Ignored(ignored)
        return AcceptResult.Accepted(
            jobs.startAttempt(command.jobId, command.generation, workerId, leaseTtl, command.eventId),
        )
    }
}

/**
 * 수락할 수 있으면 null. 앞의 이유가 우선한다.
 *
 * [effectiveApproval] 은 채널의 revision 에 지금 유효한 대본 승인이다. 작업을 먼저 잠갔으므로 콘텐츠는 잠그지 않는다.
 * 콘텐츠를 잠근 뒤 작업을 만드는 쪽과 순서가 어긋난다. 읽은 직후의 편집은 수락한 뒤의 편집과 같다.
 */
internal fun decide(
    command: JobCommand, job: LockedJob?, effectiveApproval: (channelId: UUID, revisionId: UUID) -> UUID?,
): IgnoreReason? = when {
    job == null -> IgnoreReason.JOB_NOT_FOUND
    job.channelId != command.channelId || job.type != command.type || job.subjectVersion != command.subjectVersion ->
        IgnoreReason.ENVELOPE_MISMATCH
    command.generation < job.generation -> IgnoreReason.STALE_GENERATION
    command.generation > job.generation -> IgnoreReason.GENERATION_AHEAD
    job.status != JobStatus.READY -> IgnoreReason.JOB_NOT_READY
    // 새 revision 이나 뒤의 결정이 생기면 앞의 승인은 다시 유효해지지 않는다
    job.revisionId != null && effectiveApproval(job.channelId, job.revisionId) != job.scriptApprovalId ->
        IgnoreReason.APPROVAL_STALE
    // 그대로 진행하면 jobs_attempts CHECK 에 걸려 같은 레코드를 끝없이 다시 받는다
    job.attempt >= job.maxAttempts -> IgnoreReason.ATTEMPTS_EXHAUSTED
    else -> null
}
