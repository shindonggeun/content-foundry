package foundry.domainlayer.job.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.channel.domain.model.ChannelAction
import foundry.domainlayer.content.application.port.out.ContentStore
import foundry.domainlayer.content.application.service.ScriptApprovals
import foundry.domainlayer.content.domain.model.ContentState
import foundry.domainlayer.content.domain.model.ContentStateConflictException
import foundry.global.error.ApprovalStaleException
import foundry.global.error.ResourceNotFoundException
import foundry.global.error.VersionConflictException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

internal class PlanScene(val narration: String, val videoDurationMs: Int?)

internal class PlanRevision(
    val channelId: UUID,
    val approvalId: UUID,
    val priority: List<String>,
    val scenes: List<PlanScene>,
)

/** 제작 입력을 읽는 동안 새 대본이 기존 승인을 대체하지 못하게 한다. 작업은 만들지 않는다. */
@Service
internal class GenerationPlanRevision(
    private val contents: ContentStore,
    private val access: ChannelAccess,
    private val approvals: ScriptApprovals,
) {
    @Transactional(propagation = Propagation.MANDATORY)
    fun read(actor: Actor, revisionId: UUID, expectedVersion: Int): PlanRevision {
        val found = contents.findByRevisionAndMember(revisionId, actor.userId) ?: throw ResourceNotFoundException()
        access.require(actor, found.channelId, ChannelAction.START_JOB)
        val content = contents.lock(found.channelId, found.id) ?: throw ResourceNotFoundException()
        access.require(actor, found.channelId, ChannelAction.START_JOB)
        if (content.version != expectedVersion) throw VersionConflictException()
        if (content.currentRevision?.id != revisionId) throw ApprovalStaleException()
        val approval = approvals.requireEffective(content.channelId, content.id)
        val settings = approval.productionSettings ?: throw ApprovalStaleException()
        if (content.archivedAt != null || content.state != ContentState.ASSETS_PENDING) {
            throw ContentStateConflictException(content.state)
        }
        val revision = contents.findRevisionByMember(content.id, approval.revision.revisionNo, actor.userId)
            ?: throw ResourceNotFoundException()
        if (revision.summary.id != revisionId || revision.summary.contentHash != approval.revision.contentHash) {
            throw ApprovalStaleException()
        }
        return PlanRevision(
            content.channelId, approval.id, settings.values.productionModePriority.map { it.name },
            revision.scenes.sortedBy { it.seq }.map {
                val scene = it.content
                PlanScene(scene.narration, scene.durationMs.takeUnless { scene.videoPrompt.isNullOrBlank() })
            },
        )
    }
}
