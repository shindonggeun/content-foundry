package foundry.domainlayer.discovery.application.service

import foundry.domainlayer.discovery.application.port.out.TopicCandidateStore
import foundry.domainlayer.discovery.domain.model.NewSignal
import foundry.domainlayer.discovery.domain.model.ScoreEvidence
import foundry.domainlayer.discovery.domain.model.questionHash
import foundry.domainlayer.discovery.domain.model.score
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** [created] 가 false 면 이미 있던 후보에 묶였다. */
class Recorded(val candidateId: UUID, val created: Boolean)

/** 피드, CSV, 직접 입력이 함께 쓰는 저장 경로. */
@Component
class CandidateRecorder(private val candidates: TopicCandidateStore) {
    /**
     * 신호를 후보에 묶고 점수를 다시 매긴다. 같은 질문이 [signals] 안에 여럿이어도 후보는 하나다.
     * 후보의 상태는 바꾸지 않는다. 제외한 후보에 다시 들어와도 제외한 채로 둔다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun record(channelId: UUID, signals: List<NewSignal>): List<Recorded> {
        val questions = signals.groupBy { questionHash(it.question) }.toSortedMap()
        val recorded = questions.mapValues { (hash, same) ->
            val id = UUID.randomUUID()
            val memo = same.firstNotNullOfOrNull { it.memo }
            val candidate = candidates.upsert(id, channelId, same.first().question, hash, memo, score(ScoreEvidence()))
            Recorded(candidate, created = candidate == id)
        }
        // 제목이 그 사이 바뀐 항목은 두 작업에서 다른 후보에 붙는다. 이때도 신호의 유일 제약을 같은 순서로 잡는다
        questions.flatMap { (hash, same) -> same.map { recorded.getValue(hash).candidateId to it } }
            .sortedBy { (_, signal) -> signal.itemHash.orEmpty() }
            .forEach { (candidateId, signal) -> candidates.insertSignal(channelId, candidateId, signal) }
        recorded.values.forEach { candidates.saveScore(it.candidateId, score(candidates.findEvidence(it.candidateId))) }
        return recorded.values.toList()
    }
}
