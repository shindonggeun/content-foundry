package foundry.domainlayer.discovery.application.service

import foundry.domainlayer.discovery.application.port.out.ResearchReader
import foundry.domainlayer.discovery.application.port.out.ResearchRunStore
import foundry.domainlayer.discovery.domain.model.HeldClaim
import foundry.domainlayer.discovery.domain.model.ResearchDraft
import foundry.domainlayer.discovery.domain.model.ResearchHold
import foundry.domainlayer.discovery.domain.model.ResearchProgress
import foundry.domainlayer.discovery.domain.model.ResearchRevision
import foundry.domainlayer.job.application.service.JobCompletion
import foundry.domainlayer.job.domain.model.AcceptedJob
import foundry.domainlayer.job.domain.model.PermanentJobException
import foundry.domainlayer.topic.application.service.TopicReader
import foundry.domainlayer.topic.domain.model.Topic
import org.springframework.transaction.support.TransactionOperations
import java.util.UUID

/** 작업이 회수되거나 취소됐거나, 실행기가 종료 중이다. 실행기가 이 실행의 결과를 버린다. */
class ResearchLeaseLostException(jobId: UUID) : RuntimeException("lease 를 잃었거나 종료 중이라 조사를 멈춥니다: $jobId")

/**
 * 조사 실행을 옮기는 트랜잭션. 규칙은 `docs/workflow-design.md` 의 "조사 실행의 단계" 다.
 *
 * 접수, 회차 저장, 근거 승인이 주제를 먼저 잠그므로 `topics`, `jobs` 순서로 잠근다. 작업 행을 커밋까지 잠가, 그 사이 회수되거나
 * 취소된 실행은 아무것도 남기지 못한다.
 */
class ResearchSteps(
    private val topics: TopicReader,
    private val runs: ResearchRunStore,
    private val research: ResearchReader,
    private val approvals: EvidenceApprovals,
    private val recorder: ResearchRecorder,
    private val sealed: SealedResearchReader,
    private val completion: JobCompletion,
    private val transactions: TransactionOperations,
) {
    /**
     * 이어 가도 되는지 다시 확인하고 [move] 를 함께 커밋한다. [move] 가 던지면 모두 되돌린다. 이미 끝난 실행이거나, 이어 갈 수 없어
     * 보류했으면 [move] 를 부르지 않고 null 이다.
     *
     * @throws PermanentJobException 실행 행이 없다. 그 표가 생기기 전에 접수한 작업이고, 누가 시작했는지 몰라 만들 수도 없다
     * @throws ResearchLeaseLostException lease 를 잃었거나 종료 유예가 지났다
     */
    fun <T : Any> advance(job: AcceptedJob, move: Step.() -> T): T? = transactions.execute {
        // 종료 유예가 지나면 lease 는 남은 채 interrupt 만 걸린다
        if (Thread.currentThread().isInterrupted) throw ResearchLeaseLostException(job.id)
        val target = runs.find(job.id) ?: throw PermanentJobException("RESEARCH_RUN_MISSING")
        val topic = checkNotNull(topics.lock(job.channelId, target.topicId)) { "실행의 주제가 없습니다: ${job.id}" }
        if (!completion.heartbeat(job)) throw ResearchLeaseLostException(job.id)
        // 잠금을 기다리는 사이 바뀌었을 수 있다
        val run = checkNotNull(runs.find(job.id))
        if (run.ended) return@execute null
        val changed = changeOf(topic, run) ?: return@execute Step(job, topic, run).move()
        runs.hold(run.id, changed)
        null
    }

    private fun changeOf(topic: Topic, run: ResearchProgress): ResearchHold? {
        val latest = research.latestRevision(topic.channelId, topic.id) ?: 0
        return when {
            !topic.status.allowsContent -> ResearchHold.TOPIC_CLOSED
            latest != (run.researchRevision ?: run.baseResearchRevision) -> ResearchHold.RESEARCH_CHANGED
            // 저장한 회차를 사람이 승인하는 것은 정상 순서다
            run.researchRevision == null && approvals.findEffective(topic.channelId, topic.id, latest) != null ->
                ResearchHold.EVIDENCE_APPROVED
            else -> null
        }
    }

    /** 잠그고 다시 확인한 실행. [advance] 안에서만 쓴다. */
    inner class Step internal constructor(private val job: AcceptedJob, private val topic: Topic, val run: ResearchProgress) {
        val channelId: UUID get() = topic.channelId
        val title: String get() = topic.title
        val brief: String? get() = topic.brief

        /** 커밋한 뒤에 [answerId] 를 보낸다. */
        fun ask(conversationId: UUID, answerId: UUID) = runs.open(run.id, conversationId, answerId, job.generation)

        /** 기다리던 답변을 온전히 받았다. 확인할 주장이 들었다. */
        fun collected() = runs.saveCollected(run.id)

        /** 기다리던 답변이 쓸 수 없이 끝났다. 다음에 새로 보낸다. */
        fun forgetAnswer() = runs.clearOpen(run.id)

        /** 저장하지 않고 [draft] 의 문제를 모두 찾는다. 다시 쓴 답변이면 [first] 는 처음 조사한 답변이다. */
        fun inspect(draft: ResearchDraft, scope: ReadScope, first: ResearchDraft?): InspectedResearch =
            recorder.inspect(topic, draft, scope, first)

        /** [inspected] 는 이 단계에서 확인했고 문제가 없다. 기다리는 답변이 없을 때만 부른다. */
        fun record(inspected: InspectedResearch) =
            runs.saveRecorded(run.id, recorder.save(inspected).pack.revision.researchRevision)

        fun rewrite() = runs.startRewrite(run.id)

        /** 이 실행이 저장한 회차. `DRAFT` 에서만 부른다. */
        fun recorded(): SealedResearch {
            val revision = ResearchRevision(topic.channelId, topic.id, checkNotNull(run.researchRevision))
            return checkNotNull(sealed.find(revision)) { "저장한 회차가 없습니다: $revision" }
        }

        /** 기다리던 답변을 온전히 받았고 읽을 수 있는 초안이다. 실행을 끝낸다. */
        fun complete() = runs.complete(run.id)

        fun hold(reason: ResearchHold, claims: List<HeldClaim> = emptyList()) = runs.hold(run.id, reason, claims)
    }
}
