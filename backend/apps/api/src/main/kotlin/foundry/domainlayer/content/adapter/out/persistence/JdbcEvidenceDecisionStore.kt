package foundry.domainlayer.content.adapter.out.persistence

import foundry.domainlayer.content.application.port.out.EvidenceDecisionStore
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.EvidenceDecision
import foundry.global.persistence.instant
import foundry.global.persistence.uuid
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.util.UUID
import kotlin.jvm.optionals.getOrNull

private const val COLUMNS = "id, topic_id, subject_version, subject_hash, decision, notes, decided_at"

/** `approvals` 의 근거 승인. 주제와 회차는 값으로만 적고, 봉인한 최근 회차인지는 V35 의 FK 와 트리거가 본다. */
@Repository
class JdbcEvidenceDecisionStore(private val jdbc: JdbcClient) : EvidenceDecisionStore {
    override fun append(
        channelId: UUID,
        topicId: UUID,
        researchRevision: Int,
        subjectHash: String,
        decision: ApprovalDecision,
        notes: String?,
        actorId: UUID,
        traceId: String,
    ): EvidenceDecision = jdbc
        .sql(
            """
            INSERT INTO approvals
                (id, channel_id, kind, subject_id, topic_id, subject_version, subject_hash, decision_no, decision,
                 notes, actor_id, trace_id)
            SELECT :id, :channelId, 'EVIDENCE', :topicId, :topicId, :researchRevision, :subjectHash,
                   COALESCE(max(decision_no), 0) + 1, :decision, :notes, :actorId, :traceId
            FROM approvals WHERE kind = 'EVIDENCE' AND subject_id = :topicId
            RETURNING $COLUMNS
            """,
        )
        .param("id", UUID.randomUUID())
        .param("channelId", channelId)
        .param("topicId", topicId)
        .param("researchRevision", researchRevision)
        .param("subjectHash", subjectHash)
        .param("decision", decision.name)
        .param("notes", notes)
        .param("actorId", actorId)
        .param("traceId", traceId)
        .query { rs, _ -> rs.toDecision() }
        .single()

    override fun findLatest(channelId: UUID, topicId: UUID): EvidenceDecision? = jdbc
        .sql(
            """
            SELECT $COLUMNS FROM approvals
            WHERE kind = 'EVIDENCE' AND subject_id = :topicId AND channel_id = :channelId
            ORDER BY decision_no DESC
            LIMIT 1
            """,
        )
        .param("topicId", topicId)
        .param("channelId", channelId)
        .query { rs, _ -> rs.toDecision() }
        .optional().getOrNull()

    private fun ResultSet.toDecision() = EvidenceDecision(
        id = uuid("id"),
        topicId = uuid("topic_id"),
        researchRevision = getInt("subject_version"),
        subjectHash = getString("subject_hash"),
        decision = ApprovalDecision.valueOf(getString("decision")),
        notes = getString("notes"),
        decidedAt = instant("decided_at"),
    )
}
