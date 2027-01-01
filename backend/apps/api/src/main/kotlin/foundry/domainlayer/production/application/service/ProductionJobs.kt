package foundry.domainlayer.production.application.service

import foundry.domainlayer.job.application.service.JobIntake
import foundry.domainlayer.job.domain.model.Job
import foundry.domainlayer.job.domain.model.JobRevision
import foundry.domainlayer.job.domain.model.JobType
import foundry.domainlayer.job.domain.model.NewJob
import foundry.domainlayer.production.domain.model.Production
import foundry.domainlayer.production.domain.model.ProductionScene
import foundry.domainlayer.production.domain.model.RenderJob
import foundry.global.error.UnprocessableRequestException
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** 제작을 접수하는 쪽([FirstReviews], [SceneRemakes])이 함께 쓰는, 장면 작업과 그것을 기다리는 합성의 접수. */
@Service
@Profile("api")
class ProductionJobs(private val jobs: JobIntake, private val sceneJobs: SceneJobs) {
    /** 이 제작의 합성 작업. 만든 순서다. */
    fun findRenders(production: Production): List<Job> =
        generateSequence(1) { it + 1 }.map { jobs.find(production.channelId, RenderJob(production.id, it).id) }.takeWhile { it != null }
            .filterNotNull().toList()

    /** 새 접수가 대신하는 [last] 의 작업을 취소한다. [continued] 는 [SceneJobs.replacedJobs] 의 것이다. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun cancelReplaced(actorId: UUID, last: Production, continued: Boolean, traceId: String) {
        // 잠그는 순서가 하나가 되게 합성과 장면 작업을 한 번에 넘긴다
        val replaced = findRenders(last).map { it.id } + sceneJobs.replacedJobs(last, continued)
        jobs.cancelUnfinished(actorId, last.channelId, replaced, traceId)
    }

    /**
     * [scenes] 의 영상을 만드는 작업과 그것을 기다리는 [round] 번째 합성을 넣고 합성 작업을 돌려준다. [cancelReplaced] 뒤에 부른다.
     * @throws UnprocessableRequestException 장면을 만들 수 없거나, 만들 계정이 없다
     * @throws foundry.domainlayer.job.application.service.JobStateConflictException 제작이나 장면을 만드는 공급사를 정지했다
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun enqueue(
        actorId: UUID, production: Production, round: Int, scenes: List<ProductionScene>, revisionNo: Int, traceId: String,
    ): Job {
        val render = RenderJob(production.id, round)
        val revision = JobRevision(production.contentId, production.revisionId, revisionNo, production.approvals.script)
        val videos = try {
            sceneJobs.enqueue(actorId, production, scenes, revision, traceId)
        } catch (refused: SceneJobsRefusedException) {
            throw UnprocessableRequestException(refused.problems.reasons())
        }
        // 기다릴 영상이 없으면 바로 실행한다. 의존이 없는 WAITING_DEPENDENCY 는 아무도 열지 않는다
        return jobs.enqueue(
            actorId, NewJob(render.id, production.channelId, JobType.RENDER_FINAL, render.toInput(), traceId, revision), after = videos,
        )
    }
}
