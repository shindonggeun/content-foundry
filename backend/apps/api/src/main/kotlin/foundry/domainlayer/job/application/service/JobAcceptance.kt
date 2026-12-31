package foundry.domainlayer.job.application.service

import foundry.domainlayer.content.application.service.ScriptApprovals
import foundry.domainlayer.job.application.port.out.InboxStore
import foundry.domainlayer.job.application.port.out.JobStore
import foundry.domainlayer.job.application.port.out.ProductionPauseStore
import foundry.domainlayer.job.domain.model.AcceptResult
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

/** 정지한 채널에 작업을 새로 만들지 않는다. 이미 만든 작업의 명령은 [JobAcceptance] 가 보류하고, 조회·종료·회수는 막지 않는다. */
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
internal fun ProductionPausePolicy.blocksJobStart(channelId: UUID, provider: ProductionPause.Provider? = null) =
    blockers(channelId, ProductionStep.Start(provider)).isNotEmpty()

internal fun ProductionPausePolicy.requireJobStart(channelId: UUID, provider: ProductionPause.Provider? = null) {
    if (blocksJobStart(channelId, provider)) throw JobStateConflictException()
}

/**
 * 명령의 수락. inbox, lease, attempt 를 함께 커밋한다. 호출자는 이 메서드가 돌아온 뒤에 offset 을 확정한다.
 *
 * 정지한 채널의 작업은 시도를 쓰지 않고 `RETRY_WAIT` 로 보류한다. 명령을 확정하지 않고 다시 받으면 같은 파티션 뒤에 있는
 * 다른 채널의 명령까지 재개를 기다린다. 재개하면 복구 스캔이 새 generation 의 명령을 낸다.
 */
@Transactional
class JobAcceptance(
    private val jobs: JobStore,
    private val inbox: InboxStore,
    private val approvals: ScriptApprovals,
    private val pauses: ProductionPauseStore,
    private val workerId: String,
    private val leaseTtl: Duration,
) {
    /** 예외가 나면 아무것도 남지 않으므로 같은 명령을 다시 처리한다. */
    fun accept(command: JobCommand): AcceptResult {
        val job = jobs.lock(command.jobId)
        val ignored = decide(command, job) { channelId, revisionId -> approvals.findEffective(channelId, revisionId)?.id }
        // 무시로 기록하면 때가 돼도 실행되지 않는다
        check(ignored != null || job?.due == true) { "next_run_at 보다 먼저 온 명령입니다" }
        // 유효한 명령만 정지를 본다. 정지와 재개는 이 트랜잭션이 끝날 때까지 기다린다
        val held = ignored == null && pauses.lockStart(command.channelId).blocksJobStart(command.channelId)
        val reason = if (held) PRODUCTION_HELD else ignored?.name
        if (!inbox.record(command.type.consumerRole, command.eventId, reason)) return AcceptResult.Duplicate
        if (held) {
            jobs.hold(command.jobId, PRODUCTION_HELD, HOLD_DELAY)
            return AcceptResult.Held
        }
        if (ignored == IgnoreReason.APPROVAL_STALE) {
            jobs.stop(command.jobId, JobStatus.READY, JobStatus.BLOCKED, ignored.name)
        }
        if (ignored != null) return AcceptResult.Ignored(ignored)
        return AcceptResult.Accepted(
            jobs.startAttempt(command.jobId, command.generation, workerId, leaseTtl, command.eventId),
        )
    }

    companion object {
        /**
         * 보류한 이유. `inbox_events.reason` 과 `jobs.last_error_code` 에 적는다. 실행하다 공급사에 보내기 직전에 막힌
         * `PRODUCTION_PAUSED` 와 다르다. 그쪽은 시도를 쓰고, 공급사만 정지했으면 정지 중에도 다시 실행한다.
         */
        const val PRODUCTION_HELD = "PRODUCTION_HELD"

        /**
         * 정지를 보지 않는 이전 orchestrator 는 정지 중에도 새 명령을 내고 worker 는 그때마다 다시 보류한다. 그 간격이다.
         * 이 버전의 스캔은 재개할 때까지 건너뛰므로, 재개하기 직전에 보류한 작업만 이만큼 늦는다.
         */
        val HOLD_DELAY: Duration = Duration.ofSeconds(60)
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
