package foundry.domainlayer.job.application.port.out

import foundry.domainlayer.job.application.service.JobStateConflictException
import foundry.domainlayer.job.domain.model.AcceptedJob
import foundry.domainlayer.job.domain.model.AttemptEnd
import foundry.domainlayer.job.domain.model.EventEnvelope
import foundry.domainlayer.job.domain.model.Job
import foundry.domainlayer.job.domain.model.JobPosition
import foundry.domainlayer.job.domain.model.JobRevision
import foundry.domainlayer.job.domain.model.JobStatus
import foundry.domainlayer.job.domain.model.JobType
import foundry.domainlayer.job.domain.model.LockedJob
import foundry.domainlayer.job.domain.model.NewJob
import foundry.domainlayer.job.domain.model.PermanentJobException
import foundry.domainlayer.job.domain.model.RetryableJobException
import foundry.domainlayer.job.domain.model.attemptEnd
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * [releaseDueRetries], [reclaimExpired], [releaseWaiting] 은 여러 프로세스가 함께 불러도 한 작업을 한 번만 바꾼다.
 * 다른 트랜잭션이 잠근 작업은 기다리지 않고 건너뛰고, 이 빌드가 모르는 종류의 작업은 건드리지 않는다.
 */
interface JobStore {
    /**
     * 바로 실행할 수 있는 작업을 만든다. 같은 주제에 끝나지 않은 조사 작업이 있으면 [JobStateConflictException] 이다.
     */
    fun insertReady(job: NewJob): Job

    /**
     * [dependencies] 가 모두 성공해야 실행하는 작업을 만든다. 이미 모두 성공했으면 READY, 아니면 WAITING_DEPENDENCY 다.
     * 비어 있거나 같은 채널에 없는 작업이 있으면 거절하고, 취소된 작업이 있으면 [JobStateConflictException] 이다.
     *
     * 이 트랜잭션이 커밋할 때까지 필요한 작업은 끝나지 못한다([finish]). 그래서 마지막 결과 이벤트를 놓치지 않는다.
     */
    fun insertAfter(job: NewJob, dependencies: Set<UUID>): Job

    /** 시도 이력까지 읽는다. 작업이 없거나 [userId] 가 그 채널의 멤버가 아니면 null. */
    fun findByMember(jobId: UUID, userId: UUID): Job?

    /** 채널의 작업 하나. 시도 이력은 읽지 않는다. 다른 채널의 작업이거나 이 빌드가 모르는 종류면 null. */
    fun find(channelId: UUID, jobId: UUID): Job?

    /**
     * 채널의 작업을 [after] 다음부터 [limit] 개까지 시도 이력과 함께. [status], [contentId], [topicId] 는 null 이면 거르지
     * 않는다. [contentId] 는 그 콘텐츠의 모든 revision 의 작업이고, [topicId] 는 그 주제가 대상인 작업이다. 이 빌드가 모르는
     * 종류의 작업은 뺀다.
     */
    fun findByChannel(
        channelId: UUID, status: JobStatus?, contentId: UUID?, topicId: UUID?, after: JobPosition?, limit: Int,
    ): List<Job>

    /**
     * 주제에 아직 끝나지 않은 [type] 작업이 있다. 사람을 기다리는 작업도 끝나지 않은 것이다. 실행 중에 취소한 작업은 앞의 lease 가
     * 끝날 때까지 끝나지 않은 것으로 본다. 그때까지 앞의 실행은 취소된 줄 모르고 요청을 보낼 수 있다.
     */
    fun hasUnfinished(channelId: UUID, topicId: UUID, type: JobType): Boolean

    /** 대본 승인 [target] 으로 만든 [type] 의 작업과 그 상태. 잠그지 않는다. */
    fun findStatuses(channelId: UUID, type: JobType, target: JobRevision): Map<UUID, JobStatus>

    /** revision 의 대본 승인 [approvalId] 로 만든 [type] 의 작업. 순서는 정하지 않고 시도 이력은 읽지 않는다. 잠그지 않는다. */
    fun findByApproval(channelId: UUID, type: JobType, revisionId: UUID, approvalId: UUID): List<Job>

    /** [jobIds] 의 작업이 기다리도록 접수한 앞 작업. 이미 끝난 것도 있다. */
    fun findDependencies(channelId: UUID, jobIds: Collection<UUID>): Set<UUID>

    /** [jobIds] 가운데 실행 중에 취소했고 앞의 lease 가 끝나지 않은 것. [hasUnfinished] 가 끝나지 않은 것으로 보는 취소와 같다. */
    fun findCancelledButLeased(channelId: UUID, jobIds: Collection<UUID>): Set<UUID>

    /**
     * 행을 잠그고 읽는다. 같은 작업을 바꾸는 트랜잭션은 모두 이 잠금부터 잡는다. 콘텐츠나 주제도 잠그는 트랜잭션만 `contents`,
     * `topics` 를 먼저 잠근다. 접수가 그 순서로 잠그므로 거꾸로 잠그면 교착한다.
     */
    fun lock(jobId: UUID): LockedJob?

    /** [statuses] 중 하나일 때만 잠그고 읽는다. 아니면 다른 트랜잭션이 잠근 행도 기다리지 않고 null 이다. */
    fun lock(jobId: UUID, statuses: Collection<JobStatus>): LockedJob?

    /** 잠근 READY 작업을 RUNNING 으로 바꾸고 새 lease 와 시도를 기록한다. */
    fun startAttempt(
        jobId: UUID, generation: Int, workerId: String, leaseTtl: Duration, commandEventId: UUID,
    ): AcceptedJob

    /** [lock] 으로 잠근 READY 작업을 실행하지 않고 [delay] 뒤의 `RETRY_WAIT` 로 바꾼다. 시도와 generation 은 그대로다. */
    fun hold(jobId: UUID, reason: String, delay: Duration)

    /** [job] 이 lease 를 아직 갖고 있으면 지금부터 [leaseTtl] 까지 늘린다. 잃었으면 아무것도 바꾸지 않고 false. */
    fun extendLease(job: AcceptedJob, leaseTtl: Duration): Boolean

    /** [job] 이 lease 를 아직 갖고 있으면 작업과 시도를 [end] 로 닫는다. 잃었으면 아무것도 바꾸지 않고 null. */
    fun finish(job: AcceptedJob, end: AttemptEnd): Job?

    /**
     * [lock] 으로 잠근 작업을 새 generation 의 READY 로 바꾼다. 남은 시도가 없으면 하나 늘린다. 끝난 조사 작업을 다시 열려는데
     * 같은 주제의 다른 조사 작업이 끝나지 않았으면 [JobStateConflictException] 이다.
     */
    fun redispatch(jobId: UUID): Job

    /**
     * [lock] 으로 잠근 작업을 [from] 에서 실행하지 않는 [to] 로 바꾸고, 실행 중이었으면 lease 와 열린 시도도 닫는다.
     * 그 실행은 lease 가 끝날 때까지 취소된 줄 모를 수 있어, 끝날 시각을 다음 실행 시각으로 남긴다.
     * [errorCode] 가 null 이면 앞의 오류를 그대로 둔다.
     */
    fun stop(jobId: UUID, from: JobStatus, to: JobStatus, errorCode: String? = null): Job

    /** [completedJobId] 를 기다리던 작업 중 필요한 작업이 모두 성공한 것을 READY 로 바꾼다. 이 빌드가 모르는 종류는 그대로 둔다. */
    fun releaseDependents(completedJobId: UUID, channelId: UUID): List<Job>

    /** 다시 시도할 시각이 된 작업을 새 generation 의 READY 로 바꾼다. 정지한 채널의 작업은 재개할 때까지 그대로 둔다. */
    fun releaseDueRetries(limit: Int): List<Job>

    /**
     * lease 가 만료된 작업을 회수하고 열린 시도를 닫는다. [externalEffects] 에 있는 종류는 NEEDS_RECONCILIATION,
     * 시도를 다 쓴 작업은 FAILED, 나머지는 새 generation 의 READY 가 된다.
     */
    fun reclaimExpired(externalEffects: Set<JobType>, limit: Int): List<Job>

    /** 필요한 작업이 모두 성공한 지 [grace] 가 지났는데도 기다리는 작업을 READY 로 바꾼다. 정지한 채널은 건너뛴다. */
    fun releaseWaiting(grace: Duration, limit: Int): List<Job>
}

/** relay 가 잡은 outbox 행. [envelope] 은 저장된 JSON 이고, relay 가 모르는 필드도 그대로 보낸다. */
class ClaimedEvent(
    val eventId: UUID,
    val topicSuffix: String,
    val partitionKey: String,
    val envelope: String,
    val createdAt: Instant,
    /** 로그에만 쓴다. */
    val traceId: String? = null,
    val jobId: UUID? = null,
    val contentId: UUID? = null,
)

interface OutboxStore {
    /** 이벤트를 만드는 변경과 같은 트랜잭션에서 부른다. */
    fun append(topicSuffix: String, partitionKey: String, envelope: EventEnvelope)

    /** 보낼 때가 된 행을 [ttl] 동안 [token] 으로 잡는다. 다른 relay 가 잡은 행은 기다리지 않고 건너뛴다. */
    fun claimDue(token: UUID, limit: Int, ttl: Duration): List<ClaimedEvent>

    /** [token] 으로 잡은 행만 바꾼다. 만료됐어도 다시 잡히지 않았으면 바꾼다. broker 가 받은 것은 사실이다. */
    fun markSent(token: UUID, eventIds: Collection<UUID>): Int
}

fun interface EventPublisher {
    /** [sendWithin] 안에 전송을 시작하고, broker 가 ACK 한 이벤트만 돌려준다. 실패와 결과 불명은 예외 없이 뺀다. */
    fun publish(events: List<ClaimedEvent>, sendWithin: Duration): Set<UUID>
}

interface InboxStore {
    /** [ignoredReason] 이 null 이면 수락으로 적는다. [role] 이 이미 처리한 이벤트면 아무것도 바꾸지 않고 false. */
    fun record(role: String, eventId: UUID, ignoredReason: String?): Boolean
}

/** worker 는 구현이 있는 [type] 의 토픽만 구독한다. */
interface JobHandler {
    val type: JobType

    /**
     * 트랜잭션 밖의 실행 스레드에서 부른다. 정상 반환이 성공이므로 끝내지 못했으면 예외를 던진다.
     * [RetryableJobException] 과 [PermanentJobException] 이 아닌 예외는 결과를 모르는 것으로 본다([attemptEnd]).
     *
     * 외부 효과가 있는 종류는 작업 하나에 요청 하나만 제출한다. 요청의 키에는 generation 을 넣는다
     * (`"$jobId:$generation"`). 이런 종류의 generation 은 자동 경로에서는 앞의 요청이 접수되지 않은 것이 확실할 때만
     * 오르고, 그 밖에는 사람이 외부 상태를 확인한 뒤에만 올린다(`JobService.reconcile`). 그래서 키마다 한 번만 보내면
     * 모르는 사이에 같은 요청이 되풀이되지 않는다. 장면 작업만 정산까지 끝난 실패를 장면마다 한 번 자동으로 다시 보낸다(ADR-088).
     * 조사 작업은 단계마다 요청을 보내고, 키를 받지 않는 구독이라 보내기 전에 적은 빈 답변으로 같은 일을 한다(ADR-092).
     *
     * 작업이 취소되거나 lease 를 잃으면 [Lease.lost] 가 true 가 되고 interrupt 가 걸린다. 종료 유예가 지났을 때는
     * interrupt 만 걸린다. 어느 쪽이든 그 뒤의 반환과 예외는 버린다. 작업은 이미 취소나 회수로 바뀌었거나 lease 가
     * 만료되면 회수된다(`JobRecovery`). 바로 돌아와야 한다. 돌아올 때까지 자리를 잡고 있어 구독이 멈춘다.
     */
    fun run(job: AcceptedJob, lease: Lease)
}

class Lease {
    @Volatile
    var lost = false
        internal set
}
