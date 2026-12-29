package foundry.domainlayer.content.adapter.out.persistence

import foundry.domainlayer.content.application.port.out.ScriptApprovalStore
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.RevisionSummary
import foundry.domainlayer.content.domain.model.ScriptApproval
import foundry.global.persistence.instant
import foundry.global.persistence.uuid
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.util.UUID

/** `approvals` 의 대본 승인 */
@Repository
class JdbcScriptApprovalStore(private val jdbc: JdbcClient) : ScriptApprovalStore {
    override fun append(
        channelId: UUID,
        revision: RevisionSummary,
        subjectHash: String,
        decision: ApprovalDecision,
        notes: String?,
        actorId: UUID,
        traceId: String,
    ): ScriptApproval {
        jdbc.sql(
            """
            INSERT INTO approvals
                (id, channel_id, kind, subject_id, revision_id, subject_version, subject_hash, decision_no, decision,
                 notes, actor_id, trace_id)
            SELECT :id, :channelId, 'SCRIPT', :revisionId, :revisionId, :revisionNo, :subjectHash,
                   COALESCE(max(decision_no), 0) + 1, :decision, :notes, :actorId, :traceId
            FROM approvals WHERE kind = 'SCRIPT' AND subject_id = :revisionId
            """,
        )
            .param("id", UUID.randomUUID())
            .param("channelId", channelId)
            .param("revisionId", revision.id)
            .param("revisionNo", revision.revisionNo)
            .param("subjectHash", subjectHash)
            .param("decision", decision.name)
            .param("notes", notes)
            .param("actorId", actorId)
            .param("traceId", traceId)
            .update()
        return findByRevision(channelId, revision.id, limit = 1).single()
    }

    override fun findByRevision(channelId: UUID, revisionId: UUID, limit: Int): List<ScriptApproval> = jdbc
        .sql(
            """
            SELECT a.id, a.revision_id, a.subject_version, a.subject_hash, a.decision, a.notes, a.decided_at,
                   r.content_hash, c.current_revision_id = r.id AS on_current_revision
            FROM approvals a
            JOIN content_revisions r ON r.id = a.revision_id
            JOIN contents c ON c.id = r.content_id
            WHERE a.kind = 'SCRIPT' AND a.subject_id = :revisionId AND a.channel_id = :channelId
            ORDER BY a.decision_no DESC
            LIMIT :limit
            """,
        )
        .param("revisionId", revisionId)
        .param("channelId", channelId)
        .param("limit", limit)
        .query { rs, _ -> rs.toApproval() }
        .list()

    private fun ResultSet.toApproval() = ScriptApproval(
        id = uuid("id"),
        revisionId = uuid("revision_id"),
        revisionNo = getInt("subject_version"),
        subjectHash = getString("subject_hash"),
        decision = ApprovalDecision.valueOf(getString("decision")),
        notes = getString("notes"),
        decidedAt = instant("decided_at"),
        contentHash = getString("content_hash"),
        onCurrentRevision = getBoolean("on_current_revision"),
    )
}
