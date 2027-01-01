package foundry.domainlayer.discovery.application.port.out

import foundry.domainlayer.discovery.domain.model.HeldClaim
import foundry.domainlayer.discovery.domain.model.ResearchHold
import foundry.domainlayer.discovery.domain.model.ResearchProgress
import foundry.domainlayer.discovery.domain.model.ResearchRun
import foundry.domainlayer.discovery.domain.model.ResearchRunPosition
import foundry.domainlayer.discovery.domain.model.ResearchStarter
import foundry.domainlayer.job.domain.model.Job
import java.util.UUID

interface ResearchRunStore {
    /** 조사 작업 [job] 의 실행을 첫 단계로 만든다. 작업을 만든 트랜잭션에서 부른다. [requestedBy] 의 구독으로 조사한다. */
    fun insert(job: Job, startedBy: ResearchStarter, requestedBy: UUID)

    /** 실행 행이 없는 작업이면 null. */
    fun find(jobId: UUID): ResearchProgress?

    // 아래는 모두 작업 행을 잠근 트랜잭션에서 부른다. 끝난 실행이면 DB 가 거절한다

    /** [answerId] 를 보내고 기다린다고 적는다. [generation] 은 그 작업의 `dispatch_generation` 이다. */
    fun open(id: UUID, conversationId: UUID, answerId: UUID, generation: Int)

    /** 기다리던 답변을 비운다. 단계는 그대로다. */
    fun clearOpen(id: UUID)

    /** 조사하거나 다시 쓴 답변을 확인할 주장으로 옮기고 `VERIFY` 로 간다. */
    fun saveCollected(id: UUID)

    /** 저장한 회차를 적고 `DRAFT` 로 간다. `REWRITE` 여도 다시 쓸 것이 없고 기다리는 답변이 없으면 바로 간다. 횟수는 그대로다. */
    fun saveRecorded(id: UUID, researchRevision: Int)

    /** 다시 쓴 횟수를 올리고 `REWRITE` 로 간다. */
    fun startRewrite(id: UUID)

    /** 기다리던 답변을 초안으로 적고 실행을 `COMPLETED` 로 끝낸다. */
    fun complete(id: UUID)

    /** 실행을 `HELD` 로 끝낸다. 기다리던 답변도 비운다. [claims] 는 남은 주장이고 비어 있으면 적지 않는다. */
    fun hold(id: UUID, reason: ResearchHold, claims: List<HeldClaim> = emptyList())

    /** 주제의 실행을 최근에 만든 것부터 [after] 다음으로 [limit] 개까지. 실행 행이 없는 작업은 빠진다. */
    fun findByTopic(channelId: UUID, topicId: UUID, after: ResearchRunPosition?, limit: Int): List<ResearchRun>
}
