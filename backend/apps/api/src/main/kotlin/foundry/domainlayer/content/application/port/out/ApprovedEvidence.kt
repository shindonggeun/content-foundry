package foundry.domainlayer.content.application.port.out

import java.util.UUID

/** 조사 회차의 근거 승인을 묻는 곳. 유효한지의 규칙은 discovery 가 알고 이것을 구현한다(ADR-079). */
fun interface ApprovedEvidence {
    /**
     * [researchRevision] 회차의 지금 유효한 근거 승인의 ID. 없거나 주제의 가장 최근 회차가 아니면 null.
     *
     * 한 번 무효가 된 ID 는 다시 답하지 않는다. 답하면 앞의 대본 승인이 되살아난다. 잠그지 않아 읽은 직후에 무효가 될 수 있다.
     */
    fun findEffectiveId(channelId: UUID, topicId: UUID, researchRevision: Int): UUID?
}
