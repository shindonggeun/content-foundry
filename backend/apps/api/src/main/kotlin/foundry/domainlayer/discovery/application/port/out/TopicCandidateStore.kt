package foundry.domainlayer.discovery.application.port.out

import foundry.domainlayer.content.domain.model.ContentState
import foundry.domainlayer.discovery.domain.model.CandidatePosition
import foundry.domainlayer.discovery.domain.model.CandidateStatus
import foundry.domainlayer.discovery.domain.model.NewSignal
import foundry.domainlayer.discovery.domain.model.Score
import foundry.domainlayer.discovery.domain.model.ScoreEvidence
import foundry.domainlayer.discovery.domain.model.Signal
import foundry.domainlayer.discovery.domain.model.TopicCandidate
import java.util.UUID

/** 후보를 여러 개 쓰거나 잠글 때는 질문 해시의 오름차순으로 한다. 순서가 다르면 수집과 가져오기가 서로를 기다린다. */
interface TopicCandidateStore {
    /** 같은 질문이 없으면 [id] 와 [score] 로 만들고, 있으면 그 후보를 잠근다. 있던 후보에는 비어 있던 메모만 채운다. */
    fun upsert(id: UUID, channelId: UUID, question: String, questionHash: String, memo: String?, score: Score): UUID

    /** [itemHashes] 가운데 이미 신호가 있는 것. */
    fun knownItems(channelId: UUID, sourceId: UUID, itemHashes: Collection<String>): Set<String>

    /** 같은 피드 항목의 신호가 이미 있으면 쓰지 않는다. */
    fun insertSignal(channelId: UUID, candidateId: UUID, signal: NewSignal)

    /** 이 후보의 신호에서 점수에 쓰는 것. */
    fun findEvidence(candidateId: UUID): ScoreEvidence

    fun saveScore(candidateId: UUID, score: Score)

    /** 후보가 없거나 [userId] 가 그 채널의 멤버가 아니면 null. */
    fun findByMember(candidateId: UUID, userId: UUID): TopicCandidate?

    /** 순위 순. [status] 가 null 이면 모두 읽는다. */
    fun findByChannel(channelId: UUID, status: CandidateStatus?, after: CandidatePosition?, limit: Int): List<TopicCandidate>

    /** 최근 것부터. */
    fun findSignals(candidateId: UUID, limit: Int): List<Signal>

    fun lock(candidateId: UUID): TopicCandidate

    /** 순위가 높은 OPEN 후보를 [limit] 개까지. 잠그지 않는다. */
    fun findTopOpen(channelId: UUID, limit: Int): List<UUID>

    /** 아직 OPEN 인 것만 잠근다. */
    fun lockOpen(candidateIds: List<UUID>): List<TopicCandidate>

    /** 먼저 잠그고 상태를 확인한 뒤에 부른다. 골라서 [topicId] 의 주제로 만들었다. 사람이 골랐으면 [selectedBy], 예약 실행이 골랐으면 [runId] 다. */
    fun select(candidateId: UUID, topicId: UUID, selectedBy: UUID?, runId: UUID?): TopicCandidate

    /** 먼저 잠그고 상태를 확인한 뒤에 부른다. */
    fun changeStatus(candidateId: UUID, status: CandidateStatus): TopicCandidate

    /** 상태가 [contentStates] 이고 보관하지 않은 콘텐츠와, 골랐지만 콘텐츠를 만든 적이 없는 후보의 수. */
    fun countWaiting(channelId: UUID, contentStates: Set<ContentState>): Int
}
