package foundry.domainlayer.content.adapter.out.persistence

import foundry.domainlayer.content.application.port.out.FirstReviewDecisionStore
import foundry.domainlayer.content.domain.model.ApprovalDecision
import foundry.domainlayer.content.domain.model.FirstReviewDecision
import foundry.domainlayer.content.domain.model.FirstReviewSubject
import foundry.global.persistence.instant
import foundry.global.persistence.uuid
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.util.UUID
import kotlin.jvm.optionals.getOrNull

private const val COLUMNS = "id, subject_id, subject_version, subject_hash, decision, notes, actor_id, decided_at"

/** `approvals` 의 주제 승인과 제작 승인. 채널의 대상인지와 버전은 V20, V37 의 FK 와 CHECK 가 본다. */
@Repository
class JdbcFirstReviewDecisionStore(private val jdbc: JdbcClient) : FirstReviewDecisionStore {
    override fun append(
        channelId: UUID,
        subject: FirstReviewSubject,
        subjectId: UUID,
        subjectVersion: Int,
        subjectHash: String,
        decision: ApprovalDecision,
        notes: String?,
        actorId: UUID,
        traceId: String,
    ): FirstReviewDecision = jdbc
        .sql(
            """
            INSERT INTO approvals
                (id, channel_id, kind, subject_id, ${subject.column}, subject_version, subject_hash, decision_no, decision,
                 notes, actor_id, trace_id)
            SELECT :id, :channelId, :kind, :subjectId, :subjectId, :subjectVersion, :subjectHash,
                   COALESCE(max(decision_no), 0) + 1, :decision, :notes, :actorId, :traceId
            FROM approvals WHERE kind = :kind AND subject_id = :subjectId
            RETURNING $COLUMNS
            """,
        )
        .param("id", UUID.randomUUID())
        .param("channelId", channelId)
        .param("kind", subject.name)
        .param("subjectId", subjectId)
        .param("subjectVersion", subjectVersion)
        .param("subjectHash", subjectHash)
        .param("decision", decision.name)
        .param("notes", notes)
        .param("actorId", actorId)
        .param("traceId", traceId)
        .query { rs, _ -> rs.toDecision() }
        .single()

    override fun findLatest(channelId: UUID, subject: FirstReviewSubject, subjectId: UUID): FirstReviewDecision? = jdbc
        .sql(
            """
            SELECT $COLUMNS FROM approvals
            WHERE kind = :kind AND subject_id = :subjectId AND channel_id = :channelId
            ORDER BY decision_no DESC
            LIMIT 1
            """,
        )
        .param("kind", subject.name)
        .param("subjectId", subjectId)
        .param("channelId", channelId)
        .query { rs, _ -> rs.toDecision() }
        .optional().getOrNull()

    /** 대상을 FK 로 가리키는 컬럼. */
    private val FirstReviewSubject.column: String
        get() = when (this) {
            FirstReviewSubject.TOPIC -> "approved_topic_id"
            FirstReviewSubject.PRODUCTION -> "revision_id"
        }

    private fun ResultSet.toDecision() = FirstReviewDecision(
        id = uuid("id"),
        subjectId = uuid("subject_id"),
        subjectVersion = getInt("subject_version"),
        subjectHash = getString("subject_hash"),
        decision = ApprovalDecision.valueOf(getString("decision")),
        notes = getString("notes"),
        decidedBy = uuid("actor_id"),
        decidedAt = instant("decided_at"),
    )
}
