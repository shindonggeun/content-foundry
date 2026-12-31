package foundry.domainlayer.discovery.application.port.out

import foundry.domainlayer.discovery.domain.model.ResearchRun
import foundry.domainlayer.discovery.domain.model.ResearchRunPosition
import foundry.domainlayer.job.domain.model.Job
import java.util.UUID

interface ResearchRunStore {
    /** 사람이 접수한 조사 작업 [job] 의 실행을 첫 단계로 만든다. 작업을 만든 트랜잭션에서 부른다. */
    fun insert(job: Job, requestedBy: UUID)

    /** 주제의 실행을 최근에 만든 것부터 [after] 다음으로 [limit] 개까지. 실행 행이 없는 작업은 빠진다. */
    fun findByTopic(channelId: UUID, topicId: UUID, after: ResearchRunPosition?, limit: Int): List<ResearchRun>
}
