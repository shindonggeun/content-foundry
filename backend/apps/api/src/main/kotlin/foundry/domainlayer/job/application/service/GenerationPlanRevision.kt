package foundry.domainlayer.job.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.channel.domain.model.ChannelAction
import foundry.domainlayer.content.application.port.out.ContentStore
import foundry.domainlayer.content.application.service.ScriptApprovals
import foundry.domainlayer.content.domain.model.ContentState
import foundry.domainlayer.content.domain.model.ContentStateConflictException
import foundry.domainlayer.job.domain.model.JobRevision
import foundry.global.error.ApprovalStaleException
import foundry.global.error.ResourceNotFoundException
import foundry.global.error.VersionConflictException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

internal class PlanScene(val narration: String, val videoDurationMs: Int?)

/** [target] 은 이 대본으로 만드는 작업의 대상이다. */
internal class PlanRevision(
    val channelId: UUID,
    val target: JobRevision,
    val priority: List<String>,
    val scenes: List<PlanScene>,
)

/** 제작 입력을 읽고 커밋할 때까지 새 대본이 기존 승인을 대체하지 못하게 한다. 여기서 작업을 만들지는 않는다. */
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
            content.channelId, JobRevision(content.id, revisionId, revision.summary.revisionNo, approval.id),
            settings.values.productionModePriority.map { it.name },
            revision.scenes.sortedBy { it.seq }.map {
                val scene = it.content
                PlanScene(scene.narration, scene.durationMs.takeUnless { scene.videoPrompt.isNullOrBlank() })
            },
        )
    }
}
