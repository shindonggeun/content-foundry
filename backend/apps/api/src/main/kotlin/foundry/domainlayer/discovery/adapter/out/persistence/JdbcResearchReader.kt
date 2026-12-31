package foundry.domainlayer.discovery.adapter.out.persistence

import foundry.domainlayer.discovery.application.port.out.ResearchReader
import foundry.domainlayer.discovery.application.port.out.SourcePage
import foundry.domainlayer.discovery.domain.model.ClaimSubject
import foundry.domainlayer.discovery.domain.model.ClaimType
import foundry.domainlayer.discovery.domain.model.OmittedRefutation
import foundry.domainlayer.discovery.domain.model.OmittedRefutations
import foundry.domainlayer.discovery.domain.model.ResearchRevision
import foundry.domainlayer.search.domain.model.PageProvider
import foundry.global.persistence.instant
import foundry.global.persistence.uuid
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.util.UUID
import kotlin.jvm.optionals.getOrNull

/** `OFFSET 0` 을 두는 이유는 [REVIEWS_SQL] 과 같다. */
internal const val OMITTED_REFUTATIONS_SQL = """
    WITH gone AS MATERIALIZED (
        SELECT claim_id, max(research_revision) AS research_revision
        FROM claim_pack_claims
        WHERE channel_id = :channelId AND topic_id = :topicId AND research_revision <= :researchRevision
        GROUP BY claim_id
        HAVING max(research_revision) < :researchRevision),
    places AS (
        SELECT gone.research_revision, c.claim_position, c.claim_id, c.claim_version, c.statement, c.scope, c.claim_type,
            bool_or(e.relation = 'REFUTES') AS proposed,
            COALESCE(bool_or(r.finding = 'REFUTES'), FALSE) AS confirmed,
            COALESCE(bool_or(r.locator_confirmed AND r.finding <> 'UNCHECKED'), FALSE) AS settled
        FROM gone
        CROSS JOIN LATERAL (
            SELECT * FROM claim_pack_claims
            WHERE (channel_id, topic_id, research_revision, claim_id)
                = (:channelId, :topicId, gone.research_revision, gone.claim_id)
            OFFSET 0) c
        CROSS JOIN LATERAL (
            SELECT * FROM claim_pack_evidence
            WHERE (channel_id, topic_id, research_revision, claim_position)
                = (:channelId, :topicId, gone.research_revision, c.claim_position)
            OFFSET 0) e
        LEFT JOIN LATERAL (
            SELECT * FROM claim_evidence_reviews
            WHERE (channel_id, topic_id, research_revision, claim_position, evidence_position)
                = (:channelId, :topicId, gone.research_revision, c.claim_position, e.evidence_position)
            OFFSET 0) r ON TRUE
        GROUP BY gone.research_revision, c.claim_position, c.claim_id, c.claim_version, c.statement, c.scope, c.claim_type,
            e.source_version_id, e.locator)
    SELECT research_revision, claim_position, claim_id, claim_version, statement, scope, claim_type,
        COUNT(*) AS refuting, bool_or(confirmed) AS confirmed, COUNT(*) OVER () AS total
    FROM places
    WHERE confirmed OR (proposed AND NOT settled)
    GROUP BY research_revision, claim_position, claim_id, claim_version, statement, scope, claim_type
    ORDER BY bool_or(confirmed) DESC, research_revision DESC, claim_position
    LIMIT :limit
"""

/** `claim_*`, `web_page_versions` */
@Repository
class JdbcResearchReader(private val jdbc: JdbcClient) : ResearchReader {
    override fun latestRevision(channelId: UUID, topicId: UUID): Int? = jdbc
        .sql(
            """
            SELECT research_revision FROM claim_pack_seals
            WHERE channel_id = :channelId AND topic_id = :topicId
            ORDER BY research_revision DESC
            LIMIT 1
            """,
        )
        .param("channelId", channelId)
        .param("topicId", topicId)
        .query { row, _ -> row.getInt("research_revision") }
        .optional().getOrNull()

    override fun findPages(revision: ResearchRevision): Map<UUID, SourcePage> = jdbc
        .sql(
            """
            SELECT id, url, provider, version_no, fetched_at
            FROM web_page_versions
            WHERE channel_id = :channelId AND id IN (
                SELECT source_version_id FROM claim_pack_evidence
                WHERE (channel_id, topic_id, research_revision) = (:channelId, :topicId, :researchRevision)
            )
            """,
        )
        .param("channelId", revision.channelId)
        .param("topicId", revision.topicId)
        .param("researchRevision", revision.researchRevision)
        .query { row, _ ->
            row.uuid("id") to SourcePage(
                url = row.getString("url"),
                provider = PageProvider.valueOf(row.getString("provider")),
                versionNo = row.getInt("version_no"),
                fetchedAt = row.instant("fetched_at"),
            )
        }
        .list().toMap()

    /**
     * 이어 쓰는 주장은 풀리지 않은 반박을 언제나 다음 회차로 옮기므로 마지막으로 있던 회차만 본다. 같은 위치를 여러 번 인용했으면
     * 검토는 한 행에만 있어 위치로 묶는다. 조건은 `Claim.withRefutations` 와 같다.
     */
    override fun findOmittedRefutations(revision: ResearchRevision, limit: Int): OmittedRefutations {
        var total = 0
        val claims = omittedClaims(revision, limit).query { row, _ ->
            total = row.getInt("total")
            row.omittedRefutation()
        }.list()
        return OmittedRefutations(total, claims)
    }

    private fun omittedClaims(revision: ResearchRevision, limit: Int) = jdbc
        .sql(OMITTED_REFUTATIONS_SQL)
        .param("channelId", revision.channelId)
        .param("topicId", revision.topicId)
        .param("researchRevision", revision.researchRevision)
        .param("limit", limit)

    private fun ResultSet.omittedRefutation() = OmittedRefutation(
        researchRevision = getInt("research_revision"),
        subject = ClaimSubject(
            claimId = uuid("claim_id"),
            version = getInt("claim_version"),
            statement = getString("statement"),
            scope = getString("scope"),
            type = ClaimType.valueOf(getString("claim_type")),
        ),
        refutingEvidenceCount = getInt("refuting"),
        confirmed = getBoolean("confirmed"),
    )
}
