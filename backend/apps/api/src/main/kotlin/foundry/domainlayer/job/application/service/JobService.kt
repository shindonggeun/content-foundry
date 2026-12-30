package foundry.domainlayer.job.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.channel.domain.model.ChannelAction
import foundry.domainlayer.job.application.port.out.JobStore
import foundry.domainlayer.job.application.port.out.OutboxStore
import foundry.domainlayer.job.domain.model.Job
import foundry.domainlayer.job.domain.model.JobPosition
import foundry.domainlayer.job.domain.model.JobStatus
import foundry.domainlayer.job.domain.model.JobType
import foundry.domainlayer.job.domain.model.LockedJob
import foundry.domainlayer.job.domain.model.NewJob
import foundry.global.audit.AuditEvent
import foundry.global.audit.AuditStore
import foundry.global.error.ActionNotAllowedException
import foundry.global.error.ResourceNotFoundException
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.IdempotentRequests
import foundry.global.idempotency.RequestScope
import foundry.global.idempotency.StoredResponse
import foundry.global.logging.withLogContext
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.util.UUID

/** 지금 상태나 generation 에서는 할 수 없는 요청이다. */
class JobStateConflictException : RuntimeException("지금 작업 상태에서는 할 수 없습니다")

/** 멈춘 작업을 확인한 사람의 결정. */
enum class Resolution {
    /** 다시 실행해도 되는 것을 확인했다. 새 명령을 낸다. */
    REDISPATCH,

    /** 더 실행하지 않는다. */
    ABANDON,
}

enum class JobActionReason { CHANNEL_ACCESS_DENIED, NEEDS_RECONCILIATION, JOB_STATE_CONFLICT, TARGET_ARCHIVED }

class JobActionAvailability(val reasonCode: JobActionReason?) {
    val allowed: Boolean get() = reasonCode == null
}

class JobActions(val retry: JobActionAvailability, val cancel: JobActionAvailability)

class JobWithActions(val job: Job, val actions: JobActions)

/** [next] 는 이 쪽의 마지막 자리다. 다음 쪽이 없으면 null. */
class JobPage(val items: List<JobWithActions>, val next: JobPosition?)

/** [externalEffect] 는 테스트만 바꾼다. Spring 은 넣을 빈이 없으면 기본값을 쓴다. */
@Service
class JobService(
    private val access: ChannelAccess,
    private val requests: IdempotentRequests,
    private val jobs: JobStore,
    private val outbox: OutboxStore,
    private val audit: AuditStore,
    private val externalEffect: (JobType) -> Boolean = JobType::externalEffect,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /**
     * 주제 발굴을 접수한다. 작업과 outbox, 감사, 멱등 기록을 함께 커밋하고 Kafka 는 부르지 않는다.
     *
     * 발굴 범위와 커서가 생기기 전(P2)에는 요청 하나가 실행 하나다. 그래서 멱등 기록의 ID 를 작업 입력에 넣는다.
     */
    @Transactional
    fun startDiscoveryRun(
        actor: Actor,
        channelId: UUID,
        request: IdempotentRequest,
        traceId: String,
        respond: (Job) -> StoredResponse,
    ): StoredResponse {
        access.require(actor, channelId, ChannelAction.START_JOB)
        return requests.run(RequestScope(actor.userId, channelId), request) { requestId ->
            val job = enqueue(channelId, JobType.DISCOVERY_RUN, mapOf("requestId" to requestId.toString()), traceId)
            audit.record(AuditEvent(actor.userId, channelId, "JOB_REQUESTED", "JOB", job.id, traceId))
            respond(job)
        }
    }

    fun get(actor: Actor, jobId: UUID): Job =
        jobs.findByMember(jobId, actor.userId) ?: throw ResourceNotFoundException()

    fun getWithActions(actor: Actor, jobId: UUID): JobWithActions {
        val job = get(actor, jobId)
        return JobWithActions(job, actions(job, canControl(actor, job.channelId)))
    }

    fun list(
        actor: Actor,
        channelId: UUID,
        status: JobStatus?,
        contentId: UUID?,
        after: JobPosition?,
        limit: Int,
    ): JobPage {
        access.require(actor, channelId, ChannelAction.VIEW)
        val canControl = canControl(actor, channelId)
        val found = jobs.findByChannel(channelId, status, contentId, after, limit + 1)
        val items = found.take(limit)
        val last = items.lastOrNull()?.takeIf { found.size > limit }
        return JobPage(items.map { JobWithActions(it, actions(it, canControl)) }, last?.let { JobPosition(it.createdAt, it.id) })
    }

    /**
     * 실패로 끝난 작업에 새 명령을 낸다. 시도를 다 썼으면 한 번만 더 실행한다.
     *
     * 외부 효과가 있는 작업은 받지 않는다. 접수된 뒤 실패한 요청일 수 있어 다시 보내면 비용이 또 든다. [reconcile] 로 연다.
     */
    @Transactional
    fun retry(
        actor: Actor, jobId: UUID, request: IdempotentRequest, traceId: String, respond: (Job) -> StoredResponse,
    ): StoredResponse = control(actor, jobId, ChannelAction.CONTROL_JOB, request) { job ->
        if (retryReason(job.status, externalEffect(job.type)) != null) throw JobStateConflictException()
        val retried = redispatch(jobId)
        record(actor, "JOB_RETRIED", retried, traceId, "from" to job.status, "generation" to retried.dispatchGeneration)
        respond(retried)
    }

    /** 실행 중이던 worker 는 다음 heartbeat 가 거절될 때 멈추고, 그 결과는 적지 못한다. */
    @Transactional
    fun cancel(
        actor: Actor, jobId: UUID, request: IdempotentRequest, traceId: String, respond: (Job) -> StoredResponse,
    ): StoredResponse = control(actor, jobId, ChannelAction.CONTROL_JOB, request) { job ->
        val next = cancelled(job.status, externalEffect(job.type)) ?: throw JobStateConflictException()
        val stopped = jobs.stop(jobId, job.status, next, "CANCEL_REQUESTED".takeIf { next == JobStatus.NEEDS_RECONCILIATION })
        record(actor, "JOB_CANCELLED", stopped, traceId, "from" to job.status, "to" to next, "generation" to job.generation)
        respond(stopped)
    }

    /**
     * DB 로는 알 수 없는 사실을 사람이 확인하고 푼다. 결과를 모르는 작업은 둘 다 할 수 있고, 명령이 사라진 READY 와
     * 외부 효과가 있는 작업의 FAILED 는 다시 내기만 할 수 있다.
     *
     * 취소한 외부 요청은 앞의 lease 가 끝난 뒤에만 다시 낸다. 그때까지는 앞의 실행이 취소된 줄 모르고 요청을 보낼 수 있다.
     *
     * @param status 확인한 작업의 상태. 밀린 명령이 실행돼 응답을 잃으면 generation 은 그대로인 채 상태만 바뀐다
     * @param generation 확인한 작업의 generation. 둘 중 하나라도 다르면 확인한 내용이 지금 작업의 것이 아니다
     */
    @Transactional
    fun reconcile(
        actor: Actor,
        jobId: UUID,
        resolution: Resolution,
        status: JobStatus,
        generation: Int,
        request: IdempotentRequest,
        traceId: String,
        respond: (Job) -> StoredResponse,
    ): StoredResponse = control(actor, jobId, ChannelAction.RECONCILE_JOB, request) { job ->
        val allowed = when (job.status) {
            JobStatus.NEEDS_RECONCILIATION -> resolution == Resolution.ABANDON || job.due
            JobStatus.READY -> resolution == Resolution.REDISPATCH
            JobStatus.FAILED -> resolution == Resolution.REDISPATCH && externalEffect(job.type)
            else -> false
        }
        if (job.status != status || job.generation != generation || !allowed) throw JobStateConflictException()
        val resolved = when (resolution) {
            Resolution.REDISPATCH -> redispatch(jobId)
            Resolution.ABANDON -> jobs.stop(jobId, job.status, JobStatus.CANCELLED)
        }
        record(
            actor, "JOB_RECONCILED", resolved, traceId,
            "resolution" to resolution, "from" to job.status, "generation" to resolved.dispatchGeneration,
            "lastErrorCode" to job.lastErrorCode,
        )
        respond(resolved)
    }

    /** 권한을 확인하고 [change] 를 한 번만 커밋한다. 판정은 잠근 행으로만 한다. 권한을 볼 때 읽은 상태는 그 사이 바뀔 수 있다. */
    private fun control(
        actor: Actor,
        jobId: UUID,
        action: ChannelAction,
        request: IdempotentRequest,
        change: (LockedJob) -> StoredResponse,
    ): StoredResponse {
        val channelId = get(actor, jobId).channelId
        access.require(actor, channelId, action)
        return requests.run(RequestScope(actor.userId, channelId), request) {
            change(checkNotNull(jobs.lock(jobId)))
        }
    }

    /** 없는 채널과 멤버십 상실은 계속 같은 404 다. 역할이 모자란 멤버만 조회용 비활성 상태로 바꾼다. */
    private fun canControl(actor: Actor, channelId: UUID): Boolean = try {
        access.require(actor, channelId, ChannelAction.CONTROL_JOB)
        true
    } catch (_: ActionNotAllowedException) {
        false
    }

    private fun actions(job: Job, canControl: Boolean): JobActions {
        if (!canControl) {
            val denied = JobActionAvailability(JobActionReason.CHANNEL_ACCESS_DENIED)
            return JobActions(denied, denied)
        }
        val external = externalEffect(job.type)
        val cancelReason = when {
            cancelled(job.status, external) != null -> null
            job.status == JobStatus.NEEDS_RECONCILIATION -> JobActionReason.NEEDS_RECONCILIATION
            else -> JobActionReason.JOB_STATE_CONFLICT
        }
        val retryBlock = retryReason(job.status, external)
            ?: JobActionReason.TARGET_ARCHIVED.takeIf { job.targetArchived }
        return JobActions(JobActionAvailability(retryBlock), JobActionAvailability(cancelReason))
    }

    private fun redispatch(jobId: UUID): Job = jobs.redispatch(jobId).also { outbox.appendCommand(it) }

    private fun record(actor: Actor, action: String, job: Job, traceId: String, vararg details: Pair<String, Any?>) {
        audit.record(
            AuditEvent(
                actor.userId, job.channelId, action, "JOB", job.id, traceId,
                details.filter { it.second != null }.associate { (name, value) -> name to "$value" },
            ),
        )
        logAfterCommit(job) {
            log.info("사람이 작업을 바꿨습니다 action={} status={} generation={}", action, job.status, job.dispatchGeneration)
        }
    }

    private fun enqueue(channelId: UUID, type: JobType, input: Map<String, String>, traceId: String): Job {
        val job = jobs.insertReady(NewJob(UUID.randomUUID(), channelId, type, input, traceId))
        outbox.appendCommand(job)
        logAfterCommit(job) { log.info("작업을 접수했습니다 type={}", job.type) }
        return job
    }

    /** 롤백된 변경을 했다고 남기지 않는다. 이 요청이 아니라 작업을 접수한 요청의 traceId 를 붙인다. */
    private fun logAfterCommit(job: Job, write: () -> Unit) = TransactionSynchronizationManager.registerSynchronization(
        object : TransactionSynchronization {
            override fun afterCommit() = withLogContext(job.traceId, job.id, job.revision?.contentId, write)
        },
    )
}

private fun retryReason(status: JobStatus, externalEffect: Boolean): JobActionReason? = when (status) {
    JobStatus.NEEDS_RECONCILIATION -> JobActionReason.NEEDS_RECONCILIATION
    JobStatus.FAILED -> JobActionReason.NEEDS_RECONCILIATION.takeIf { externalEffect }
    else -> JobActionReason.JOB_STATE_CONFLICT
}

/**
 * 취소한 작업의 상태. 취소할 수 없으면 null.
 *
 * 실행 중인 외부 요청은 이미 접수됐을 수 있다. 사람이 대조할 때까지 끝난 것으로 적지 않는다.
 */
private fun cancelled(status: JobStatus, externalEffect: Boolean): JobStatus? = when (status) {
    JobStatus.RUNNING -> if (externalEffect) JobStatus.NEEDS_RECONCILIATION else JobStatus.CANCELLED
    JobStatus.WAITING_DEPENDENCY, JobStatus.READY, JobStatus.RETRY_WAIT, JobStatus.AWAITING_INPUT, JobStatus.BLOCKED ->
        JobStatus.CANCELLED
    JobStatus.SUCCEEDED, JobStatus.FAILED, JobStatus.CANCELLED, JobStatus.NEEDS_RECONCILIATION -> null
}
