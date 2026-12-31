package foundry.domainlayer.content.adapter.out.persistence

import foundry.domainlayer.content.application.port.out.FinalVideoDecisionStore
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.FinalVideoDecision
import foundry.global.persistence.instant
import foundry.global.persistence.uuid
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.util.UUID
import kotlin.jvm.optionals.getOrNull

private const val COLUMNS = "id, render_id, subject_version, subject_hash, decision, notes, decided_at"

/** `approvals` 의 최종 영상 승인. 채널의 완성본인지와 제작의 번호는 V43 의 FK 와 트리거가 본다. */
@Repository
class JdbcFinalVideoDecisionStore(private val jdbc: JdbcClient) : FinalVideoDecisionStore {
    override fun append(
        channelId: UUID,
        renderId: UUID,
        productionNo: Int,
        subjectHash: String,
        decision: ApprovalDecision,
        notes: String?,
        actorId: UUID,
        traceId: String,
    ): FinalVideoDecision = jdbc
        .sql(
            """
            INSERT INTO approvals
                (id, channel_id, kind, subject_id, render_id, subject_version, subject_hash, decision_no, decision,
                 notes, actor_id, trace_id)
            SELECT :id, :channelId, 'FINAL_VIDEO', :renderId, :renderId, :productionNo, :subjectHash,
                   COALESCE(max(decision_no), 0) + 1, :decision, :notes, :actorId, :traceId
            FROM approvals WHERE kind = 'FINAL_VIDEO' AND subject_id = :renderId
            RETURNING $COLUMNS
            """,
        )
        .param("id", UUID.randomUUID())
        .param("channelId", channelId)
        .param("renderId", renderId)
        .param("productionNo", productionNo)
        .param("subjectHash", subjectHash)
        .param("decision", decision.name)
        .param("notes", notes)
        .param("actorId", actorId)
        .param("traceId", traceId)
        .query { rs, _ -> rs.toDecision() }
        .single()

    override fun findLatest(channelId: UUID, renderId: UUID): FinalVideoDecision? = jdbc
        .sql(
            """
            SELECT $COLUMNS FROM approvals
            WHERE kind = 'FINAL_VIDEO' AND subject_id = :renderId AND channel_id = :channelId
            ORDER BY decision_no DESC
            LIMIT 1
            """,
        )
        .param("renderId", renderId)
        .param("channelId", channelId)
        .query { rs, _ -> rs.toDecision() }
        .optional().getOrNull()

    override fun readsCommitted(): Boolean =
        jdbc.sql("SHOW transaction_isolation").query(String::class.java).single() == "read committed"

    private fun ResultSet.toDecision() = FinalVideoDecision(
        id = uuid("id"),
        renderId = uuid("render_id"),
        productionNo = getInt("subject_version"),
        subjectHash = getString("subject_hash"),
        decision = ApprovalDecision.valueOf(getString("decision")),
        notes = getString("notes"),
        decidedAt = instant("decided_at"),
    )
}
