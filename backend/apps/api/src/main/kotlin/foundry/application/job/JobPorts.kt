package foundry.application.job

import java.time.Duration
import java.time.Instant
import java.util.UUID

/** 채널을 대상으로 하는 새 작업. [parameterHash] 는 [input] 의 해시이고 업무 멱등 키의 일부다. */
class NewJob(
    val id: UUID,
    val channelId: UUID,
    val type: JobType,
    val input: Map<String, String>,
    val parameterHash: String,
    val traceId: String,
)

interface JobStore {
    /** 바로 실행할 수 있는 작업을 만든다. */
    fun insertReady(job: NewJob): Job

    /** 시도 이력까지 읽는다. 작업이 없거나 [userId] 가 그 채널의 멤버가 아니면 null. */
    fun findByMember(jobId: UUID, userId: UUID): Job?

    /** 행을 잠그고 읽는다. 같은 작업을 바꾸는 트랜잭션은 모두 이 잠금부터 잡는다. */
    fun lockForAcceptance(jobId: UUID): JobForAcceptance?

    /** 잠근 READY 작업을 RUNNING 으로 바꾸고 새 lease 와 시도를 기록한다. */
    fun startAttempt(
        jobId: UUID, generation: Int, workerId: String, leaseTtl: Duration, commandEventId: UUID,
    ): AcceptedJob

    /** [job] 이 lease 를 아직 갖고 있으면 지금부터 [leaseTtl] 까지 늘린다. 잃었으면 아무것도 바꾸지 않고 false. */
    fun extendLease(job: AcceptedJob, leaseTtl: Duration): Boolean

    /** [job] 이 lease 를 아직 갖고 있으면 작업과 시도를 성공으로 닫는다. 잃었으면 아무것도 바꾸지 않고 null. */
    fun succeed(job: AcceptedJob): Job?

    /** [completedJobId] 를 기다리던 작업 중 필요한 작업이 모두 성공한 것을 READY 로 바꾼다. */
    fun releaseDependents(completedJobId: UUID, channelId: UUID): List<Job>
}

/** relay 가 잡은 outbox 행. [envelope] 은 저장된 JSON 이고, relay 가 모르는 필드도 그대로 보낸다. */
class ClaimedEvent(
    val eventId: UUID,
    val topicSuffix: String,
    val partitionKey: String,
    val envelope: String,
    val createdAt: Instant,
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
     *
     * lease 를 잃으면 [Lease.lost] 가 true 가 되고 interrupt 가 걸린다. 종료 유예가 지났을 때는 interrupt 만 걸린다.
     * 어느 쪽이든 그 뒤의 반환과 예외는 버리고 작업은 RUNNING 으로 남는다.
     */
    fun run(job: AcceptedJob, lease: Lease)
}

class Lease {
    @Volatile
    var lost = false
        internal set
}
