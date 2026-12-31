package foundry.domainlayer.production.adapter.out.persistence

import foundry.domainlayer.production.application.port.out.ProductionStore
import foundry.domainlayer.production.domain.model.Production
import foundry.domainlayer.production.domain.model.ProductionApprovals
import foundry.global.persistence.uuid
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.util.UUID
import kotlin.jvm.optionals.getOrNull

private const val COLUMNS = "id, channel_id, content_id, revision_id, production_no, " +
    "topic_approval_id, evidence_approval_id, script_approval_id, production_approval_id"

/** `productions` */
@Repository
class JdbcProductionStore(private val jdbc: JdbcClient) : ProductionStore {
    override fun append(channelId: UUID, contentId: UUID, revisionId: UUID, approvals: ProductionApprovals): Production = jdbc
        .sql(
            """
            INSERT INTO productions ($COLUMNS)
            SELECT :id, :channelId, :contentId, :revisionId, COALESCE(max(production_no), 0) + 1,
                   :topicApproval, :evidenceApproval, :scriptApproval, :productionApproval
            FROM productions WHERE content_id = :contentId
            RETURNING $COLUMNS
            """,
        )
        .param("id", UUID.randomUUID())
        .param("channelId", channelId)
        .param("contentId", contentId)
        .param("revisionId", revisionId)
        .param("topicApproval", approvals.topic)
        .param("evidenceApproval", approvals.evidence)
        .param("scriptApproval", approvals.script)
        .param("productionApproval", approvals.production)
        .query { rs, _ -> rs.toProduction() }
        .single()

    override fun find(channelId: UUID, productionId: UUID): Production? = jdbc
        .sql("SELECT $COLUMNS FROM productions WHERE channel_id = :channelId AND id = :productionId")
        .param("channelId", channelId)
        .param("productionId", productionId)
        .query { rs, _ -> rs.toProduction() }
        .optional().getOrNull()

    override fun findCurrent(channelId: UUID, contentId: UUID): Production? = jdbc
        .sql(
            """
            SELECT $COLUMNS FROM productions
            WHERE channel_id = :channelId AND content_id = :contentId
            ORDER BY production_no DESC
            LIMIT 1
            """,
        )
        .param("channelId", channelId)
        .param("contentId", contentId)
        .query { rs, _ -> rs.toProduction() }
        .optional().getOrNull()

    private fun ResultSet.toProduction() = Production(
        id = uuid("id"),
        channelId = uuid("channel_id"),
        contentId = uuid("content_id"),
        revisionId = uuid("revision_id"),
        productionNo = getInt("production_no"),
        approvals = ProductionApprovals(
            topic = uuid("topic_approval_id"),
            evidence = uuid("evidence_approval_id"),
            script = uuid("script_approval_id"),
            production = uuid("production_approval_id"),
        ),
    )
}
