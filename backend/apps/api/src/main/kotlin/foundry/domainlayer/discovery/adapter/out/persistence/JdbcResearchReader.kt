package foundry.domainlayer.discovery.adapter.out.persistence

import foundry.domainlayer.discovery.application.port.out.ResearchReader
import foundry.domainlayer.discovery.application.port.out.SourcePage
import foundry.domainlayer.discovery.domain.model.ResearchRevision
import foundry.domainlayer.search.domain.model.PageProvider
import foundry.global.persistence.instant
import foundry.global.persistence.uuid
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.util.UUID
import kotlin.jvm.optionals.getOrNull

/** `claim_pack_seals`, `web_page_versions` */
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
}
