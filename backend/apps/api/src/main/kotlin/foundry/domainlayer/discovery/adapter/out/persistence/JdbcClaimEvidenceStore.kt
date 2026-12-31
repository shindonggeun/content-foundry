package foundry.domainlayer.discovery.adapter.out.persistence

import foundry.domainlayer.discovery.application.port.out.ClaimEvidenceAsset
import foundry.domainlayer.discovery.application.port.out.ClaimEvidenceAssetReader
import foundry.domainlayer.discovery.application.port.out.ClaimPackReader
import foundry.domainlayer.discovery.application.port.out.ClaimPackWriter
import foundry.domainlayer.discovery.application.port.out.EvidenceReviewReader
import foundry.domainlayer.discovery.domain.model.Claim
import foundry.domainlayer.discovery.domain.model.ClaimEvidence
import foundry.domainlayer.discovery.domain.model.ClaimPack
import foundry.domainlayer.discovery.domain.model.ClaimSubject
import foundry.domainlayer.discovery.domain.model.ClaimType
import foundry.domainlayer.discovery.domain.model.EvidenceFinding
import foundry.domainlayer.discovery.domain.model.EvidenceKey
import foundry.domainlayer.discovery.domain.model.EvidenceRelation
import foundry.domainlayer.discovery.domain.model.ResearchRevision
import foundry.domainlayer.discovery.domain.model.SourceReview
import foundry.domainlayer.discovery.domain.model.SourceVersion
import foundry.domainlayer.search.domain.model.PageProvider
import foundry.domainlayer.search.domain.model.WebUrl
import foundry.global.error.kinds
import foundry.global.persistence.instantOrNull
import foundry.global.persistence.uuid
import org.springframework.dao.DataAccessException
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional
import java.sql.ResultSet
import java.sql.Types
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * 한 회차의 검토와 그 근거, 원문. `OFFSET 0` 은 서브쿼리가 펼쳐지지 않게 막아 검토 한 행마다 유일 인덱스로 한 행만 찾게 한다.
 * 펼쳐지면 회차 조건이 모든 테이블에 퍼진다. 통계에 없는 채널은 테이블마다 1행으로 추정돼 회차 전체를 행마다 다시 읽고, 원문이
 * 수십 개면 몇 초가 걸린다. 원문을 `id` 로만 찾는 것도 같은 이유다. 채널이 같은지는 FK 가 지킨다.
 */
internal const val REVIEWS_SQL = """
    SELECT r.claim_position, e.locator, r.source_version_id,
           p.provider, p.url, s.origin_id, s.superseded, r.locator_confirmed, r.rights_confirmed, r.expires_at, r.finding
    FROM (
        SELECT r.* FROM claim_evidence_reviews r
        JOIN claim_pack_seals USING (channel_id, topic_id, research_revision)
        WHERE (r.channel_id, r.topic_id, r.research_revision) = (:channelId, :topicId, :researchRevision)
          AND r.claim_position IN (:positions)
        OFFSET 0) r
    CROSS JOIN LATERAL (
        SELECT locator FROM claim_pack_evidence
        WHERE (channel_id, topic_id, research_revision, claim_position, evidence_position, source_version_id)
            = (r.channel_id, r.topic_id, r.research_revision, r.claim_position, r.evidence_position, r.source_version_id)
        OFFSET 0) e
    CROSS JOIN LATERAL (
        SELECT origin_id, superseded FROM claim_pack_sources
        WHERE (channel_id, topic_id, research_revision, source_version_id)
            = (r.channel_id, r.topic_id, r.research_revision, r.source_version_id)
        OFFSET 0) s
    CROSS JOIN LATERAL (
        SELECT provider, url FROM web_page_versions WHERE id = r.source_version_id
        OFFSET 0) p
    WHERE p.provider = 'HTTP'
"""

@Repository
class JdbcClaimEvidenceStore(
    private val jdbc: JdbcClient,
    private val batches: NamedParameterJdbcTemplate,
) : ClaimPackReader, EvidenceReviewReader, ClaimPackWriter, ClaimEvidenceAssetReader {

    @Transactional
    override fun save(pack: ClaimPack, reviews: Collection<SourceReview>) = save(pack, reviews, emptyList())

    @Transactional
    override fun save(pack: ClaimPack, reviews: Collection<SourceReview>, assets: Collection<ClaimEvidenceAsset>) {
        val revision = pack.revision
        // PostgreSQL의 text는 NUL을 받을 수 없고, 짝 없는 surrogate는 전송 중 다른 글자로 바뀔 수 있다.
        for (claim in pack.claims) {
            requireStorable(claim.subject.statement)
            requireStorable(claim.subject.scope)
            claim.evidence.forEach { requireStorable(it.locator) }
        }
        val positions = mutableMapOf<EvidenceKey, EvidencePosition>()
        val evidenceRows = pack.claims.flatMapIndexed { claimIndex, claim ->
            claim.evidence.mapIndexed { evidenceIndex, item ->
                val position = EvidencePosition(claimIndex + 1, evidenceIndex + 1)
                positions.putIfAbsent(EvidenceKey(claim.subject, item.sourceVersionId, item.locator), position)
                revision.parameters()
                    .addValue("claimPosition", position.claim)
                    .addValue("evidencePosition", position.evidence)
                    .addValue("sourceVersionId", item.sourceVersionId)
                    .addValue("locator", item.locator)
                    .addValue("relation", item.relation.name)
                    .addValue("url", item.url, Types.VARCHAR)
            }
        }

        val reviewedKeys = mutableSetOf<EvidenceKey>()
        val reviewedSources = mutableMapOf<UUID, SourceVersion>()
        val matchedReviews = reviews.map { review ->
            require(review.revision == revision) { "Review belongs to another research revision" }
            val position = requireNotNull(positions[review.key]) { "Review does not match the claim evidence" }
            require(reviewedKeys.add(review.key)) { "Duplicate claim evidence review" }
            val previous = reviewedSources.putIfAbsent(review.key.sourceVersionId, review.source)
            require(previous == null || previous == review.source) { "Conflicting review source metadata" }
            position to review
        }
        val pages = findPages(revision.channelId, reviewedSources.keys)
        val httpSources = reviewedSources.filter { (id, reviewSource) ->
            val page = requireNotNull(pages[id]) { "Reviewed page version is missing from the channel" }
            if (page.provider == PageProvider.FAKE) return@filter false
            require(reviewSource.provider == page.provider && reviewSource.url.value == page.url) {
                "Review does not match the saved HTTP page"
            }
            true
        }

        jdbc.sql(
            """
            INSERT INTO claim_packs (channel_id, topic_id, research_revision)
            VALUES (:channelId, :topicId, :researchRevision)
            """,
        ).paramSource(revision.parameters()).update()

        batch(
            """
            INSERT INTO claim_pack_claims
                (channel_id, topic_id, research_revision, claim_position, claim_id, claim_version, statement, scope, claim_type)
            VALUES (:channelId, :topicId, :researchRevision, :claimPosition, :claimId, :claimVersion, :statement, :scope, :claimType)
            """,
            pack.claims.mapIndexed { index, claim ->
                val subject = claim.subject
                revision.parameters()
                    .addValue("claimPosition", index + 1)
                    .addValue("claimId", subject.claimId)
                    .addValue("claimVersion", subject.version)
                    .addValue("statement", subject.statement)
                    .addValue("scope", subject.scope)
                    .addValue("claimType", subject.type.name)
            },
        )
        batch(
            """
            INSERT INTO claim_pack_evidence
                (channel_id, topic_id, research_revision, claim_position, evidence_position, source_version_id, locator, relation, url)
            VALUES (:channelId, :topicId, :researchRevision, :claimPosition, :evidencePosition, :sourceVersionId, :locator, :relation, :url)
            """,
            evidenceRows,
        )
        // 동시에 여러 회차가 같은 원문을 등록해도 원천 행을 같은 순서로 잠근다.
        val sourceRows = httpSources.toSortedMap().map { (id, source) ->
            revision.parameters()
                .addValue("sourceVersionId", id)
                .addValue("originId", source.originId)
                .addValue("superseded", source.superseded)
        }
        batch(
            """
            INSERT INTO claim_source_origins (channel_id, source_version_id, origin_id)
            VALUES (:channelId, :sourceVersionId, :originId)
            ON CONFLICT (channel_id, source_version_id) DO NOTHING
            """,
            sourceRows,
        )
        batch(
            """
            INSERT INTO claim_pack_sources (channel_id, topic_id, research_revision, source_version_id, origin_id, superseded)
            VALUES (:channelId, :topicId, :researchRevision, :sourceVersionId, :originId, :superseded)
            """,
            sourceRows,
        )
        batch(
            """
            INSERT INTO claim_evidence_reviews
                (channel_id, topic_id, research_revision, claim_position, evidence_position, source_version_id,
                 locator_confirmed, rights_confirmed, expires_at, finding)
            VALUES (:channelId, :topicId, :researchRevision, :claimPosition, :evidencePosition, :sourceVersionId,
                    :locatorConfirmed, :rightsConfirmed, :expiresAt, :finding)
            """,
            matchedReviews.filter { (_, review) -> review.key.sourceVersionId in httpSources }.map { (position, review) ->
                revision.parameters()
                    .addValue("claimPosition", position.claim)
                    .addValue("evidencePosition", position.evidence)
                    .addValue("sourceVersionId", review.key.sourceVersionId)
                    .addValue("locatorConfirmed", review.locatorConfirmed)
                    .addValue("rightsConfirmed", review.rightsConfirmed)
                    .addValue(
                        "expiresAt", review.expiresAt?.truncatedTo(ChronoUnit.MICROS)?.atOffset(ZoneOffset.UTC),
                        Types.TIMESTAMP_WITH_TIMEZONE,
                    )
                    .addValue("finding", review.finding.name)
            },
        )

        batch(
            """
            INSERT INTO claim_evidence_assets
                (id, channel_id, topic_id, research_revision, claim_position, evidence_position, asset_id)
            VALUES (:id, :channelId, :topicId, :researchRevision, :claimPosition, :evidencePosition, :assetId)
            """,
            assets.sortedBy { it.assetId }.map { link ->
                revision.parameters()
                    .addValue("id", link.id)
                    .addValue("claimPosition", link.claimPosition)
                    .addValue("evidencePosition", link.evidencePosition)
                    .addValue("assetId", link.assetId)
            },
        )

        jdbc.sql(
            """
            INSERT INTO claim_pack_seals (channel_id, topic_id, research_revision)
            VALUES (:channelId, :topicId, :researchRevision)
            """,
        ).paramSource(revision.parameters()).update()
    }

    override fun findAssets(revision: ResearchRevision): List<ClaimEvidenceAsset> = jdbc.sql(
        """
        SELECT a.id, a.claim_position, a.evidence_position, a.asset_id
        FROM claim_evidence_assets a
        JOIN claim_pack_seals USING (channel_id, topic_id, research_revision)
        WHERE (channel_id, topic_id, research_revision) = (:channelId, :topicId, :researchRevision)
        ORDER BY a.claim_position, a.evidence_position, a.id
        """,
    ).paramSource(revision.parameters())
        .query { row, _ ->
            ClaimEvidenceAsset(row.uuid("id"), row.getInt("claim_position"), row.getInt("evidence_position"), row.uuid("asset_id"))
        }.list()

    // 한 주장을 50개 위치에서 반복 인용해도 긴 문장과 범위를 한 번만 읽는다.
    private fun subjects(revision: ResearchRevision): Map<Int, ClaimSubject> =
        jdbc.sql(
            """
            SELECT c.claim_position, c.claim_id, c.claim_version, c.statement, c.scope, c.claim_type
            FROM claim_pack_claims c
            JOIN claim_pack_seals USING (channel_id, topic_id, research_revision)
            WHERE (channel_id, topic_id, research_revision) = (:channelId, :topicId, :researchRevision)
            ORDER BY c.claim_position
            """,
        ).paramSource(revision.parameters())
            .query { row, _ -> row.getInt("claim_position") to row.claimSubject() }.list().toMap()

    override fun find(revision: ResearchRevision): ClaimPack? {
        val claims = subjects(revision)
        if (claims.isEmpty()) return null

        val evidence = jdbc.sql(
            """
            SELECT claim_position, source_version_id, locator, relation, url
            FROM claim_pack_evidence
            WHERE (channel_id, topic_id, research_revision) = (:channelId, :topicId, :researchRevision)
            ORDER BY claim_position, evidence_position
            """,
        ).paramSource(revision.parameters())
            .query { row, _ ->
                row.getInt("claim_position") to ClaimEvidence(
                    sourceVersionId = row.uuid("source_version_id"),
                    locator = row.getString("locator"),
                    relation = EvidenceRelation.valueOf(row.getString("relation")),
                    url = row.getString("url"),
                )
            }.list().groupBy({ it.first }, { it.second })
        return ClaimPack(revision, claims.map { (position, subject) -> Claim(subject, evidence[position].orEmpty()) })
    }

    override fun find(revision: ResearchRevision, keys: Set<EvidenceKey>): Collection<SourceReview> {
        if (keys.isEmpty()) return emptyList()
        val requested = keys.mapTo(mutableSetOf()) { it.subject }
        val claims = subjects(revision).filterValues { it in requested }
        if (claims.isEmpty()) return emptyList()
        return jdbc.sql(REVIEWS_SQL).paramSource(revision.parameters().addValue("positions", claims.keys))
            .query { row, _ ->
                val subject = claims.getValue(row.getInt("claim_position"))
                val key = EvidenceKey(subject, row.uuid("source_version_id"), row.getString("locator"))
                SourceReview(
                    revision = revision,
                    key = key,
                    source = SourceVersion(
                        provider = PageProvider.valueOf(row.getString("provider")),
                        url = checkNotNull(WebUrl.parse(row.getString("url"))) { "Invalid saved HTTP page URL" },
                        originId = row.uuid("origin_id"),
                        superseded = row.getBoolean("superseded"),
                    ),
                    locatorConfirmed = row.getBoolean("locator_confirmed"),
                    rightsConfirmed = row.getBoolean("rights_confirmed"),
                    expiresAt = row.instantOrNull("expires_at"),
                    finding = EvidenceFinding.valueOf(row.getString("finding")),
                )
            }.list().filter { it.key in keys }
    }

    private fun findPages(channelId: UUID, ids: Set<UUID>): Map<UUID, SavedPage> {
        if (ids.isEmpty()) return emptyMap()
        return jdbc.sql(
            "SELECT id, provider, url FROM web_page_versions WHERE channel_id = :channelId AND id IN (:ids)",
        ).param("channelId", channelId).param("ids", ids)
            .query { row, _ ->
                row.uuid("id") to SavedPage(PageProvider.valueOf(row.getString("provider")), row.getString("url"))
            }.list().toMap()
    }

    private fun requireStorable(text: String) {
        require(text.codePoints().noneMatch { it == 0 || it in 0xD800..0xDFFF }) { "저장할 수 없는 원문 문자입니다" }
    }

    private fun batch(sql: String, rows: List<MapSqlParameterSource>) {
        if (rows.isEmpty()) return
        // PostgreSQL의 배치 오류에 주장·원문 위치·주소가 포함될 수 있어 예외 종류만 보존한다.
        try {
            rows.chunked(500).forEach { batches.batchUpdate(sql, it.toTypedArray()) }
        } catch (error: DataIntegrityViolationException) {
            throw DataIntegrityViolationException("조사 회차의 자료가 제약을 위반했습니다(${error.kinds()})")
        } catch (error: DataAccessException) {
            throw IllegalStateException("조사 회차를 저장하지 못했습니다(${error.kinds()})")
        }
    }

    private fun ResearchRevision.parameters() = MapSqlParameterSource()
        .addValue("channelId", channelId)
        .addValue("topicId", topicId)
        .addValue("researchRevision", researchRevision)

    private fun ResultSet.claimSubject() = ClaimSubject(
        claimId = uuid("claim_id"),
        version = getInt("claim_version"),
        statement = getString("statement"),
        scope = getString("scope"),
        type = ClaimType.valueOf(getString("claim_type")),
    )

    private data class EvidencePosition(val claim: Int, val evidence: Int)
    private data class SavedPage(val provider: PageProvider, val url: String)
}
