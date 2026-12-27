package foundry.application.job

import org.springframework.transaction.annotation.Transactional
import java.time.Duration

/** 명령의 수락. inbox, lease, attempt 를 함께 커밋한다. 호출자는 이 메서드가 돌아온 뒤에 offset 을 확정한다. */
@Transactional
class JobAcceptance(
    private val jobs: JobStore,
    private val inbox: InboxStore,
    private val workerId: String,
    private val leaseTtl: Duration,
) {
    /** 예외가 나면 아무것도 남지 않으므로 같은 명령을 다시 처리한다. */
    fun accept(command: JobCommand): AcceptResult {
        val job = jobs.lockForAcceptance(command.jobId)
        val ignored = decide(command, job)
        // 무시로 기록하면 때가 돼도 실행되지 않는다
        check(ignored != null || job?.due == true) { "next_run_at 보다 먼저 온 명령입니다" }
        if (!inbox.record(command.type.consumerRole, command.eventId, ignored?.name)) return AcceptResult.Duplicate
        if (ignored != null) return AcceptResult.Ignored(ignored)
        return AcceptResult.Accepted(
            jobs.startAttempt(command.jobId, command.generation, workerId, leaseTtl, command.eventId),
        )
    }
}

/** 수락할 수 있으면 null. 앞의 이유가 우선한다. */
internal fun decide(command: JobCommand, job: JobForAcceptance?): IgnoreReason? = when {
    job == null -> IgnoreReason.JOB_NOT_FOUND
    job.channelId != command.channelId || job.type != command.type || job.subjectVersion != command.subjectVersion ->
        IgnoreReason.ENVELOPE_MISMATCH
    command.generation < job.generation -> IgnoreReason.STALE_GENERATION
    command.generation > job.generation -> IgnoreReason.GENERATION_AHEAD
    job.status != JobStatus.READY -> IgnoreReason.JOB_NOT_READY
    // 그대로 진행하면 jobs_attempts CHECK 에 걸려 같은 레코드를 끝없이 다시 받는다
    job.attempt >= job.maxAttempts -> IgnoreReason.ATTEMPTS_EXHAUSTED
    else -> null
}
