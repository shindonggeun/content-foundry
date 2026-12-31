package foundry.domainlayer.content.adapter.out.persistence

import foundry.domainlayer.content.application.port.out.RevisionClaimStore
import foundry.domainlayer.content.domain.model.ClaimEntry
import foundry.domainlayer.content.domain.model.ClaimLinks
import foundry.domainlayer.content.domain.model.ClaimPlace
import foundry.domainlayer.content.domain.model.ClaimRef
import foundry.domainlayer.content.domain.model.ClaimSet
import foundry.domainlayer.content.domain.model.ClaimSetOrigin
import foundry.domainlayer.content.domain.model.ClaimTarget
import foundry.domainlayer.content.domain.model.Content
import foundry.domainlayer.content.domain.model.NoClaimReason
import foundry.domainlayer.content.domain.model.claimLinksHash
import foundry.global.persistence.uuid
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.util.UUID
import kotlin.jvm.optionals.getOrNull

/** `revision_claim_sets`, `revision_claims`. 조사 회차와 주장은 FK 로만 확인하고 읽지 않는다. */
@Repository
class JdbcRevisionClaimStore(private val jdbc: JdbcClient) : RevisionClaimStore {
    override fun append(
        content: Content,
        links: ClaimLinks,
        origin: ClaimSetOrigin,
        actorId: UUID,
        traceId: String,
    ): ClaimSet {
        val revisionId = checkNotNull(content.currentRevision) { "대본이 없는 콘텐츠입니다: ${content.id}" }.id
        val setNo = jdbc.sql(
            """
            INSERT INTO revision_claim_sets
                (revision_id, set_no, channel_id, content_id, topic_id, research_revision, entry_count, links_hash,
                 origin, created_by, trace_id)
            SELECT :revisionId, COALESCE(max(set_no), 0) + 1, :channelId, :contentId, :topicId, :researchRevision,
                   :entryCount, :linksHash, :origin, :actorId, :traceId
            FROM revision_claim_sets WHERE revision_id = :revisionId
            RETURNING set_no
            """,
        )
            .param("revisionId", revisionId)
            .param("channelId", content.channelId)
            .param("contentId", content.id)
            .param("topicId", links.topicId)
            .param("researchRevision", links.researchRevision)
            .param("entryCount", links.entries.size)
            .param("linksHash", claimLinksHash(links))
            .param("origin", origin.name)
            .param("actorId", actorId)
            .param("traceId", traceId)
            .query(Int::class.java).single()
        if (links.entries.isNotEmpty()) insertEntries(content.channelId, revisionId, setNo, links)
        return ClaimSet(setNo, origin, links)
    }

    private fun insertEntries(channelId: UUID, revisionId: UUID, setNo: Int, links: ClaimLinks) {
        val values = links.entries.flatMapIndexed { index, (place, mark) ->
            val claim = mark as? ClaimRef
            listOf(
                revisionId, setNo, index + 1, channelId, links.topicId, links.researchRevision,
                place.target.name, place.sceneSeq, claim?.claimId, claim?.version, (mark as? NoClaimReason)?.name,
            )
        }
        jdbc.sql(
            """
            INSERT INTO revision_claims
                (revision_id, set_no, entry_no, channel_id, topic_id, research_revision,
                 target, scene_seq, claim_id, claim_version, no_claim_reason)
            VALUES ${links.entries.joinToString { "(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)" }}
            """,
        ).params(values).update()
    }

    /** 커밋한 묶음은 바뀌지 않아 두 번에 나눠 읽어도 어긋나지 않는다. */
    override fun findLatest(channelId: UUID, revisionId: UUID): ClaimSet? {
        val latest = jdbc.sql(
            """
            SELECT set_no, origin, topic_id, research_revision FROM revision_claim_sets
            WHERE channel_id = ? AND revision_id = ? ORDER BY set_no DESC LIMIT 1
            """,
        ).params(channelId, revisionId).query { rs, _ ->
            val links = ClaimLinks(rs.uuid("topic_id"), rs.getInt("research_revision"), emptyList())
            ClaimSet(rs.getInt("set_no"), ClaimSetOrigin.valueOf(rs.getString("origin")), links)
        }.optional().getOrNull() ?: return null
        val entries = jdbc.sql(
            """
            SELECT target, scene_seq, claim_id, claim_version, no_claim_reason FROM revision_claims
            WHERE revision_id = ? AND set_no = ? ORDER BY entry_no
            """,
        ).params(revisionId, latest.setNo).query { rs, _ -> rs.toEntry() }.list()
        val links = ClaimLinks(latest.links.topicId, latest.links.researchRevision, entries)
        return ClaimSet(latest.setNo, latest.origin, links)
    }

    private fun ResultSet.toEntry() = ClaimEntry(
        ClaimPlace(ClaimTarget.valueOf(getString("target")), getObject("scene_seq", Int::class.javaObjectType)),
        getString("no_claim_reason")?.let(NoClaimReason::valueOf) ?: ClaimRef(uuid("claim_id"), getInt("claim_version")),
    )
}
