package foundry.domainlayer.content.application.port.out

import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.ApprovedProductionSettings
import foundry.domainlayer.content.domain.model.RevisionSummary
import foundry.domainlayer.content.domain.model.ScriptApproval
import java.util.UUID

interface ScriptApprovalStore {
    /** [revision] 의 다음 결정을 넣는다. [ContentStore.lock] 으로 콘텐츠를 잠근 뒤에 부른다. */
    fun append(
        channelId: UUID,
        revision: RevisionSummary,
        subjectHash: String,
        decision: ApprovalDecision,
        notes: String?,
        actorId: UUID,
        traceId: String,
        productionSettings: ApprovedProductionSettings?,
    ): ScriptApproval

    /**
     * revision 에 내린 결정을 마지막 것부터 [limit] 개까지. 이 채널의 revision 이 아니면 비어 있다.
     * 콘텐츠의 현재 revision 까지 한 문장으로 읽고 아무것도 잠그지 않는다.
     */
    fun findByRevision(channelId: UUID, revisionId: UUID, limit: Int): List<ScriptApproval>
}
