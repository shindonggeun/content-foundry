package foundry.domainlayer.discovery.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.channel.domain.model.ChannelAction
import foundry.domainlayer.discovery.application.port.out.ResearchAcceptance
import foundry.domainlayer.discovery.application.port.out.ResearchReader
import foundry.domainlayer.discovery.application.port.out.ResearchRunStore
import foundry.domainlayer.discovery.domain.model.ResearchStarter
import foundry.domainlayer.job.application.service.JobIntake
import foundry.domainlayer.job.application.service.JobStateConflictException
import foundry.domainlayer.job.domain.model.Job
import foundry.domainlayer.job.domain.model.JobTopic
import foundry.domainlayer.job.domain.model.JobType
import foundry.domainlayer.job.domain.model.NewJob
import foundry.domainlayer.topic.application.service.TopicReader
import foundry.global.error.ActionNotAllowedException
import foundry.global.error.ResourceNotFoundException
import foundry.global.error.UnprocessableRequestException
import foundry.global.error.VersionConflictException
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.IdempotentRequests
import foundry.global.idempotency.RequestScope
import foundry.global.idempotency.StoredResponse
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * 주제의 조사 작업과 그 진행을 적을 실행을 만든다(ADR-089, ADR-092). 접수는 주제의 상태를 바꾸지 않고 조사 회차도 만들지 않는다.
 */
@Service
@Profile("api")
class ResearchJobs(
    private val access: ChannelAccess,
    private val requests: IdempotentRequests,
    private val topics: TopicReader,
    private val research: ResearchReader,
    private val approvals: EvidenceApprovals,
    private val jobs: JobIntake,
    private val runs: ResearchRunStore,
    private val acceptance: ResearchAcceptance,
) {
    /**
     * 작업과 명령, 실행, 감사, 멱등 기록을 함께 커밋한다. 거절하면 아무것도 남기지 않아 같은 키로 다시 보낼 수 있다.
     *
     * @param researchRevision 요청한 사람이 본 가장 최근 조사 회차. 조사한 적이 없으면 0
     * @throws ResourceNotFoundException 주제가 없거나 채널의 멤버가 아니다
     * @throws ActionNotAllowedException 작업을 접수할 수 있는 역할이 아니다
     * @throws VersionConflictException 그 사이 새 회차가 생겼다
     * @throws JobStateConflictException 이 환경이 조사를 접수하지 않거나, 제작을 정지했거나, 앞의 조사가 끝나지 않았다
     * @throws UnprocessableRequestException 보류하거나 반려한 주제이거나 지금 유효한 근거 승인이 있다
     */
    @Transactional
    fun start(
        actor: Actor,
        topicId: UUID,
        researchRevision: Int,
        request: IdempotentRequest,
        traceId: String,
        respond: (Job) -> StoredResponse,
    ): StoredResponse {
        val channelId = topics.get(actor, topicId).channelId
        access.require(actor, channelId, ChannelAction.START_JOB)
        return requests.run(RequestScope(actor.userId, channelId), request) { requestId ->
            if (!acceptance.isOn()) throw JobStateConflictException()
            // 회차를 저장하거나 근거를 승인하는 쪽도 주제를 먼저 잠근다
            val topic = topics.lock(channelId, topicId) ?: throw ResourceNotFoundException()
            // 같은 키의 앞 요청이나 위의 잠금을 기다리는 사이 권한이 회수됐으면 접수하지 않고 주제의 상태도 알리지 않는다
            access.require(actor, channelId, ChannelAction.START_JOB)
            if ((research.latestRevision(channelId, topicId) ?: 0) != researchRevision) throw VersionConflictException()
            if (jobs.hasUnfinished(channelId, topicId, JobType.TOPIC_RESEARCH)) throw JobStateConflictException()
            topic.requireOpen()
            // 조사는 새 회차를 만들고, 새 회차는 앞 회차의 승인을 무효로 한다. 사람이 먼저 반려해 거둔다
            if (approvals.findEffective(channelId, topicId, researchRevision) != null) {
                throw UnprocessableRequestException(mapOf("topicId" to "근거를 이미 승인한 주제입니다"))
            }
            val job = researchJob(channelId, JobTopic(topicId, researchRevision), requestId, traceId)
            respond(jobs.enqueue(actor.userId, job).also { runs.insert(it, ResearchStarter.USER, actor.userId) })
        }
    }
}

/** [topic] 의 조사 작업. 실패하거나 취소한 뒤 같은 회차에서 다시 접수할 수 있게 [requestId] 는 요청마다 달라야 한다. */
internal fun researchJob(channelId: UUID, topic: JobTopic, requestId: UUID, traceId: String) = NewJob(
    UUID.randomUUID(), channelId, JobType.TOPIC_RESEARCH, mapOf("requestId" to "$requestId"), traceId, topic = topic,
)
