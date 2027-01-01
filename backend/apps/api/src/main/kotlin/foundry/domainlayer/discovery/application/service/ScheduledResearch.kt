package foundry.domainlayer.discovery.application.service

import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.channel.domain.model.ChannelAction
import foundry.domainlayer.connection.application.port.out.ConnectionStore
import foundry.domainlayer.discovery.application.port.out.ResearchAcceptance
import foundry.domainlayer.discovery.application.port.out.ResearchRunStore
import foundry.domainlayer.discovery.domain.model.ResearchStarter
import foundry.domainlayer.job.application.port.out.JobStore
import foundry.domainlayer.job.application.port.out.OutboxStore
import foundry.domainlayer.job.application.service.JobStateConflictException
import foundry.domainlayer.job.application.service.appendCommand
import foundry.domainlayer.job.domain.model.AcceptedJob
import foundry.domainlayer.job.domain.model.Job
import foundry.domainlayer.job.domain.model.JobTopic
import foundry.domainlayer.job.domain.model.NewJob
import foundry.domainlayer.job.domain.model.RetryableJobException
import org.slf4j.LoggerFactory
import java.util.UUID

/** 예약한 수집이 고른 소재의 조사를 사람 없이 시작한다(ADR-092). 사람의 접수는 [ResearchJobs] 다. */
class ScheduledResearch(
    private val acceptance: ResearchAcceptance,
    private val connections: ConnectionStore,
    private val access: ChannelAccess,
    private val jobs: JobStore,
    private val outbox: OutboxStore,
    private val runs: ResearchRunStore,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /**
     * 주제마다 작업과 명령, 실행을 만든다. [topicIds] 는 [picking] 이 같은 트랜잭션에서 만든 주제라 조사한 적이 없다.
     * 시작할 수 없으면 아무것도 만들지 않고 돌아온다. 고른 소재는 남으므로 사람이 접수할 수 있다.
     *
     * @throws RetryableJobException 제작을 정지했다. 고른 것까지 되돌려야 재개한 뒤 고르기와 조사를 함께 한다
     */
    fun start(picking: AcceptedJob, topicIds: List<UUID>) {
        if (!acceptance.isOn()) return
        // 구독은 연결한 사람의 것이다. 토큰은 읽지 않고, 보내기 직전에 `ChatGptAccess` 가 동의를 다시 본다
        val owner = connections.find()?.takeIf { it.allowsScheduledUse }?.connectedBy
            ?: return skip(picking, "예약 작업에 동의한 ChatGPT 연결이 없습니다")
        if (!access.allows(owner, picking.channelId, ChannelAction.START_JOB)) {
            return skip(picking, "ChatGPT 를 연결한 사람이 이 채널의 작업을 시작할 수 없습니다")
        }
        topicIds.forEach { topicId ->
            val job = insert(researchJob(picking.channelId, JobTopic(topicId, researchRevision = 0), picking.id, picking.traceId))
            outbox.appendCommand(job, causationId = picking.commandEventId)
            runs.insert(job, ResearchStarter.SCHEDULE, requestedBy = owner)
        }
        log.info("고른 소재의 조사를 접수했습니다 channelId={} jobId={} count={}", picking.channelId, picking.id, topicIds.size)
    }

    private fun insert(job: NewJob): Job = try {
        jobs.insertReady(job)
    } catch (paused: JobStateConflictException) {
        // 방금 만든 주제라 끝나지 않은 다른 조사가 없다. 남는 이유는 정지뿐이다
        throw RetryableJobException("PRODUCTION_PAUSED", cause = paused)
    }

    private fun skip(picking: AcceptedJob, reason: String) =
        log.info("고른 소재의 조사를 시작하지 않습니다. {} channelId={} jobId={}", reason, picking.channelId, picking.id)
}
