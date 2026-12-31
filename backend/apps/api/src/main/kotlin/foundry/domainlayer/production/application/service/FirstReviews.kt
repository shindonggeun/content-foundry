package foundry.domainlayer.production.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.channel.application.service.ProductionSettingsService
import foundry.domainlayer.channel.domain.model.ChannelAction
import foundry.domainlayer.content.application.service.ContentService
import foundry.domainlayer.content.application.service.FirstReviewDecisions
import foundry.domainlayer.content.application.service.RenderingContent
import foundry.domainlayer.content.application.service.ScriptApprovals
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.Content
import foundry.domainlayer.content.domain.model.ContentState
import foundry.domainlayer.content.domain.model.ContentStateConflictException
import foundry.domainlayer.content.domain.model.FirstReviewSubject
import foundry.domainlayer.content.domain.model.NewScriptDecision
import foundry.domainlayer.content.domain.model.SeenDecision
import foundry.domainlayer.job.application.service.JobIntake
import foundry.domainlayer.job.application.service.JobStateConflictException
import foundry.domainlayer.job.domain.model.Job
import foundry.domainlayer.job.domain.model.JobRevision
import foundry.domainlayer.job.domain.model.JobStatus
import foundry.domainlayer.job.domain.model.JobType
import foundry.domainlayer.job.domain.model.NewJob
import foundry.domainlayer.production.application.port.out.AcceptanceSwitch
import foundry.domainlayer.production.application.port.out.GenerationSwitch
import foundry.domainlayer.production.application.port.out.ProductionRendering
import foundry.domainlayer.production.application.port.out.ProductionStore
import foundry.domainlayer.production.domain.model.ApprovalTarget
import foundry.domainlayer.production.domain.model.Production
import foundry.domainlayer.production.domain.model.ProductionApprovals
import foundry.domainlayer.production.domain.model.ProductionProblem
import foundry.domainlayer.production.domain.model.ProductionReview
import foundry.domainlayer.production.domain.model.RenderJob
import foundry.global.audit.AuditEvent
import foundry.global.audit.AuditStore
import foundry.global.error.ApprovalStaleException
import foundry.global.error.UnprocessableRequestException
import foundry.global.idempotency.IdempotentRequest
import foundry.global.idempotency.IdempotentRequests
import foundry.global.idempotency.RequestScope
import foundry.global.idempotency.StoredResponse
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** 접수를 거절할 때 한 번에 알리는 이유의 수. */
private const val MAX_PROBLEMS = 20

/**
 * 사람이 확인한 네 대상의 버전과 해시, 그때의 제작 설정. 주제는 버전이 없다. 형식은 부르는 쪽이 검증한다.
 * [lastScriptDecision] 이 null 이면 무엇을 봤는지 보내지 않은 것이라 비교하지 않는다.
 */
class ReviewedTargets(
    val topicHash: String,
    val researchRevision: Int,
    val evidenceHash: String,
    val revisionNo: Int,
    val scriptHash: String,
    val productionHash: String,
    val productionSettingsVersion: Int,
    val lastScriptDecision: SeenDecision? = null,
)

/** [finished] 면 완성본이 있다. 완성본을 적고 작업을 끝내기 전에 멈추면 [job] 은 실패로 남을 수 있다. */
class AcceptedProduction(val production: Production, val job: Job, val finished: Boolean)

/**
 * 지금 확인하면 승인할 것과 지금 제작.
 * @param lastScriptDecisionId 현재 대본의 마지막 결정. 승인도 반려도 무효가 된 승인도 된다
 * @param acceptanceOn 이 환경이 접수를 받는지. 받는 환경에서도 제작을 정지했으면 접수하지 않는다
 */
class FirstReviewView(
    val review: ProductionReview, val lastScriptDecisionId: UUID?, val current: CurrentProduction?, val acceptanceOn: Boolean,
)

/**
 * 콘텐츠의 지금 제작. [valid] 가 아니면 확인한 뒤 내용이나 승인이 바뀌어 더 진행하지 않는다. [job] 은 마지막 합성 작업이고 [scenes] 는
 * 앱이 만드는 장면이다.
 */
class CurrentProduction(
    val production: Production, val valid: Boolean, val finished: Boolean, val job: Job, val scenes: List<SceneProgress>,
)

/** 1차 확인을 보여 주고 접수한다(ADR-087). */
@Service
@Profile("api")
class FirstReviews(
    private val access: ChannelAccess,
    private val requests: IdempotentRequests,
    private val contents: ContentService,
    private val settings: ProductionSettingsService,
    private val productions: Productions,
    private val store: ProductionStore,
    private val rendering: ProductionRendering,
    private val scripts: ScriptApprovals,
    private val decisions: FirstReviewDecisions,
    private val states: RenderingContent,
    private val jobs: JobIntake,
    private val audit: AuditStore,
    private val acceptance: AcceptanceSwitch,
    private val generation: GenerationSwitch,
    private val sceneJobs: SceneJobs,
) {
    /**
     * 지금 확인하면 승인할 것. 여러 문장으로 읽으므로 한 시점의 값을 본다.
     * @throws foundry.global.error.ResourceNotFoundException 콘텐츠가 없거나 채널의 멤버가 아니다
     * @throws ContentStateConflictException 대본 검수를 요청하지 않았거나 최종 승인을 지났다
     * @throws ApprovalStaleException 유효한 근거 승인이 없다
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun get(actor: Actor, contentId: UUID): FirstReviewView {
        val content = contents.get(actor, contentId)
        val review = review(actor, content)
        val current = productions.findCurrent(content.channelId, contentId)?.let {
            // 제작과 첫 작업은 한 트랜잭션에 적는다
            CurrentProduction(
                it, productions.peekStop(it) == null, rendering.isFinished(it), jobsOf(it).last(), sceneJobs.progress(it),
            )
        }
        val lastScriptDecision = scripts.list(actor, review.targets.script.id).items.firstOrNull()
        return FirstReviewView(review, lastScriptDecision?.id, current, acceptance.isOn())
    }

    /**
     * 네 승인, 제작, 장면과 합성 작업, 명령을 한 트랜잭션에 적는다. 하나라도 본 것과 다르면 아무것도 적지 않는다.
     *
     * 유효한 승인은 그대로 묶고 없는 것만 적는다. 근거는 따로 승인하고 와야 한다. 지금 확인한 것과 같은 앞
     * 제작이 유효하고 완성본을 만드는 중이거나 만들었으면 그 제작을 돌려준다. 멈췄으면 그 제작에 새 작업을 만들고, 내용이 바뀌었으면
     * 앞 제작의 작업을 취소하고 새 제작을 만든다.
     * @throws foundry.global.error.ResourceNotFoundException 콘텐츠가 없거나 채널의 멤버가 아니다
     * @throws foundry.global.error.ActionNotAllowedException 승인할 수 있는 역할이 아니다
     * @throws ApprovalStaleException 확인한 뒤 네 대상이나 제작 설정이 바뀌었거나, 유효한 근거 승인이 없다. 대본을 함께 승인하는데
     *   본 뒤에 내린 대본 결정이 있는 것도 같다
     * @throws ContentStateConflictException 대본 검수를 요청하지 않았거나 최종 승인을 지났다. 보관했으면 DB 가 거절한다
     * @throws UnprocessableRequestException 이대로는 완성본을 만들 수 없거나, 멈춘 장면을 새로 만들 수 없거나, 장면을 만들 계정이 없다
     * @throws JobStateConflictException 제작을 정지했거나 이 환경이 아직 합성을 받지 않는다
     */
    @Transactional
    fun approve(
        actor: Actor, contentId: UUID, reviewed: ReviewedTargets, request: IdempotentRequest, traceId: String,
        respond: (AcceptedProduction) -> StoredResponse,
    ): StoredResponse {
        val channelId = contents.get(actor, contentId).channelId
        requireApprover(actor, channelId)
        return requests.run(RequestScope(actor.userId, channelId), request) {
            productions.lock(channelId, contentId)
            // 같은 키의 앞 요청이나 잠금을 기다리는 사이 권한이 회수됐을 수 있다
            requireApprover(actor, channelId)
            states.requireActive(channelId, contentId)
            respond(accept(actor, contents.get(actor, contentId), reviewed, traceId))
        }
    }

    private fun accept(actor: Actor, content: Content, reviewed: ReviewedTargets, traceId: String): AcceptedProduction {
        val (channelId, contentId) = content.channelId to content.id
        val review = review(actor, content).also { if (!reviewed.covers(it)) throw ApprovalStaleException() }
        if (review.problems.isNotEmpty()) throw UnprocessableRequestException(review.problems.reasons())

        val last = productions.findCurrent(channelId, contentId)
        // 발음 사전만 고쳐 음성을 새로 만들었으면 앞 제작도 유효하지만, 지금 확인한 음성의 제작이 아니다
        val valid = last?.takeIf { productions.findStop(it) == null && it.approvals.production == review.productionApprovalId }
        val finished = valid != null && rendering.isFinished(valid)
        val lastJobs = last?.let(::jobsOf).orEmpty()
        // 영상을 바꿨다가 되돌리면 승인은 다시 맞지만 콘텐츠는 ASSETS_PENDING 으로 돌아가 있어 앞의 합성을 잇지 않는다
        if (valid != null && content.state != ContentState.ASSETS_PENDING) {
            lastJobs.lastOrNull()?.takeIf { finished || it.isMoving(valid, review) }?.let { return AcceptedProduction(valid, it, finished) }
        }

        if (!acceptance.isOn()) throw JobStateConflictException()

        // 완성본이 있는 제작과 승인 넷이 모두 같으면 새 제작을 만들 수 없다. 제작 승인만 새로 적는다
        val reused = valid?.takeIf { !finished }
        val script = review.scriptApprovalId ?: approveScript(actor, content, reviewed, traceId)
        states.prepare(channelId, contentId)
        // 잠그는 순서가 하나가 되게 합성과 장면 작업을 한 번에 넘긴다
        val replaced = lastJobs.map { it.id } + last?.let { sceneJobs.replacedJobs(it, continued = reused != null) }.orEmpty()
        jobs.cancelUnfinished(actor.userId, channelId, replaced, traceId)
        fun approve(subject: FirstReviewSubject, target: ApprovalTarget) = decisions.append(
            channelId, subject, target.id, target.version, target.hash, ApprovalDecision.APPROVE, notes = null, actor.userId, traceId,
        ).id
        val production = reused ?: ProductionApprovals(
            topic = review.topicApprovalId ?: approve(FirstReviewSubject.TOPIC, review.targets.topic),
            evidence = review.evidenceApprovalId,
            script = script,
            production = review.productionApprovalId?.takeIf { !finished }
                ?: approve(FirstReviewSubject.PRODUCTION, review.targets.production),
        ).let {
            // 대상을 읽은 뒤에 근거가 만료됐다. 만료는 잠금으로 막지 못한다
            if (it == last?.approvals) throw ApprovalStaleException()
            store.append(channelId, contentId, review.targets.script.id, it)
        }
        val job = enqueue(actor, production, round = if (reused != null) lastJobs.size + 1 else 1, review, traceId)
        val details = mapOf("contentId" to "$contentId", "jobId" to "${job.id}")
        audit.record(AuditEvent(actor.userId, channelId, "FIRST_REVIEW_APPROVED", "PRODUCTION", production.id, traceId, details))
        return AcceptedProduction(production, job, finished = false)
    }

    private fun review(actor: Actor, content: Content): ProductionReview {
        val revision = content.currentRevision ?: throw ContentStateConflictException(content.state)
        if (content.state != ContentState.AWAITING_SCRIPT_REVIEW && content.state.afterFirstReview() == null) {
            throw ContentStateConflictException(content.state)
        }
        val current = settings.get(actor, content.channelId)
        val review = productions.review(content.channelId, content.id, revision, current, canGenerate = generation.isOn())
        if (review.problems.isNotEmpty()) return review
        val problems = rendering.findProblems(
            content.channelId, review.scenes, review.captionPresetId, review.narrationTrackId,
            maxGeneratedMs = SceneJobs.MAX_VIDEO_MS.takeIf { review.generates },
        )
        return review.copy(problems = problems)
    }

    /**
     * 콘텐츠가 `ASSETS_PENDING` 이 된다. 사람이 본 설정 버전과 마지막 결정을 넘겨, 그 사이 바뀐 설정을 고정하거나 못 본 반려를
     * 덮지 않는다.
     */
    private fun approveScript(actor: Actor, content: Content, reviewed: ReviewedTargets, traceId: String): UUID {
        val decision = NewScriptDecision(
            ApprovalDecision.APPROVE, reviewed.revisionNo, reviewed.scriptHash, notes = null,
            productionSettingsVersion = reviewed.productionSettingsVersion, lastDecision = reviewed.lastScriptDecision,
        )
        val revision = checkNotNull(content.currentRevision).id
        return scripts.record(actor, content.channelId, content.id, revision, decision, traceId).id
    }

    private fun enqueue(actor: Actor, production: Production, round: Int, review: ProductionReview, traceId: String): Job {
        val render = RenderJob(production.id, round)
        val revision = JobRevision(
            production.contentId, production.revisionId, review.targets.script.version, production.approvals.script,
        )
        val videos = try {
            sceneJobs.enqueue(actor.userId, production, review.generatedScenes, revision, traceId)
        } catch (refused: SceneJobsRefusedException) {
            throw UnprocessableRequestException(refused.problems.reasons())
        }
        // 기다릴 영상이 없으면 바로 실행한다. 의존이 없는 WAITING_DEPENDENCY 는 아무도 열지 않는다
        return jobs.enqueue(
            actor.userId, NewJob(render.id, production.channelId, JobType.RENDER_FINAL, render.toInput(), traceId, revision),
            after = videos,
        )
    }

    /** 이 제작의 합성 작업. 만든 순서다. */
    private fun jobsOf(production: Production): List<Job> =
        generateSequence(1) { it + 1 }.map { jobs.find(production.channelId, RenderJob(production.id, it).id) }.takeWhile { it != null }
            .filterNotNull().toList()

    /** 끝까지 갈 수 있는 합성 작업인지. 막히거나 실패한 작업은 다시 접수하면 새 작업으로 바꾼다. 장면을 기다리는 작업은 그 장면도 본다. */
    private fun Job.isMoving(production: Production, review: ProductionReview): Boolean = when (status) {
        JobStatus.READY, JobStatus.RUNNING, JobStatus.RETRY_WAIT -> true
        JobStatus.WAITING_DEPENDENCY -> !sceneJobs.isStuck(production, this, review.generatedScenes)
        else -> false
    }

    /** 근거, 대본, 주제와 제작을 함께 승인하므로 두 권한이 모두 있어야 한다. */
    private fun requireApprover(actor: Actor, channelId: UUID) {
        access.require(actor, channelId, ChannelAction.APPROVE_EVIDENCE)
        access.require(actor, channelId, ChannelAction.APPROVE_SCRIPT)
    }

    private fun ReviewedTargets.covers(review: ProductionReview): Boolean = review.targets.let {
        topicHash == it.topic.hash && researchRevision == it.evidence.version && evidenceHash == it.evidence.hash &&
            revisionNo == it.script.version && scriptHash == it.script.hash && productionHash == it.production.hash &&
            productionSettingsVersion == review.settingsVersion
    }

    private fun List<ProductionProblem>.reasons(): Map<String, String> =
        groupBy({ it.sceneNo }, { it.reason }).entries.take(MAX_PROBLEMS)
            .associate { (sceneNo, reasons) -> (sceneNo?.let { "scenes/$it" } ?: "contentId") to reasons.joinToString(" · ") }
}
