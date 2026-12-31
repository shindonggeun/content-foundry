package foundry.domainlayer.content.application.service

import foundry.domainlayer.content.application.port.out.ContentStore
import foundry.domainlayer.content.application.port.out.FinalVideoDecisionStore
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.Content
import foundry.domainlayer.content.domain.model.ContentStateConflictException
import foundry.domainlayer.content.domain.model.FinalVideoDecision
import foundry.global.error.ResourceNotFoundException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** 완성본에 내린 결정을 적고 콘텐츠의 상태를 옮긴다. 권한, 해시, 승인해도 되는지는 부르는 쪽(publishing)이 먼저 본다(ADR-095). */
@Service
class FinalVideoDecisions(private val store: FinalVideoDecisionStore, private val contents: ContentStore) {
    /**
     * 결정과 상태를 함께 바꾼다. 콘텐츠를 잠그므로 이미 잠근 트랜잭션에서 부른다.
     * @throws ContentStateConflictException 완성본의 확인을 기다리는 콘텐츠가 아니다
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun record(
        channelId: UUID,
        contentId: UUID,
        renderId: UUID,
        productionNo: Int,
        subjectHash: String,
        decision: ApprovalDecision,
        notes: String?,
        actorId: UUID,
        traceId: String,
    ): FinalVideoDecision {
        val content = contents.lock(channelId, contentId) ?: throw ResourceNotFoundException()
        val next = content.state.afterFinalVideoDecision(decision) ?: throw ContentStateConflictException(content.state)
        contents.changeState(content, next)
        return store.append(channelId, renderId, productionNo, subjectHash, decision, notes, actorId, traceId)
    }

    /**
     * 커밋할 때까지 콘텐츠를 잠근다. 최종 영상을 승인한 뒤의 상태가 아니면 null. 어떤 완성본을 승인했는지는 보지 않는다.
     * 잠근 뒤에 읽는 승인이 가장 새 것이도록 `READ COMMITTED` 트랜잭션인지 확인한다.
     * @throws ResourceNotFoundException 이 채널의 콘텐츠가 아니다
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun lockApproved(channelId: UUID, contentId: UUID): Content? {
        check(store.readsCommitted()) { "READ COMMITTED 트랜잭션에서 불러야 합니다" }
        val content = contents.lock(channelId, contentId) ?: throw ResourceNotFoundException()
        return content.takeIf { it.state.isFinalVideoApproved() }
    }

    /** 완성본에 마지막으로 내린 결정. 없으면 null. 지금도 유효하다는 뜻은 아니고 아무것도 잠그지 않는다. */
    fun findLatest(channelId: UUID, renderId: UUID): FinalVideoDecision? = store.findLatest(channelId, renderId)
}
