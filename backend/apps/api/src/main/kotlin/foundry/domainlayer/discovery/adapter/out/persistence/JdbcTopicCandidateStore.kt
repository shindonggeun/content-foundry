package foundry.domainlayer.discovery.adapter.out.persistence

import foundry.domainlayer.content.domain.model.ContentState
import foundry.domainlayer.discovery.application.port.out.TopicCandidateStore
import foundry.domainlayer.discovery.domain.model.CandidatePosition
import foundry.domainlayer.discovery.domain.model.CandidateStatus
import foundry.domainlayer.discovery.domain.model.NewSignal
import foundry.domainlayer.discovery.domain.model.Score
import foundry.domainlayer.discovery.domain.model.ScoreComponent
import foundry.domainlayer.discovery.domain.model.ScoreEvidence
import foundry.domainlayer.discovery.domain.model.ScoreItem
import foundry.domainlayer.discovery.domain.model.Signal
import foundry.domainlayer.discovery.domain.model.SignalKind
import foundry.domainlayer.discovery.domain.model.TopicCandidate
import foundry.global.persistence.instant
import foundry.global.persistence.instantOrNull
import foundry.global.persistence.uuid
import foundry.global.persistence.withoutRefusedRow
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import tools.jackson.core.type.TypeReference
import tools.jackson.databind.json.JsonMapper
import java.sql.ResultSet
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.jvm.optionals.getOrNull

/** 모든 후보보다 앞. 순위의 최댓값은 500 이다. */
private val START = CandidatePosition(Int.MAX_VALUE, Instant.EPOCH, UUID(0, 0))

/** `topic_candidates`, `discovery_signals` */
@Repository
class JdbcTopicCandidateStore(private val jdbc: JdbcClient, private val json: JsonMapper) : TopicCandidateStore {
    /** 다른 트랜잭션이 같은 질문을 넣는 중이면 끝날 때까지 기다린다. DO NOTHING 은 있던 행을 잠그지도 돌려주지도 않는다. */
    override fun upsert(id: UUID, channelId: UUID, question: String, questionHash: String, memo: String?, score: Score): UUID =
        withoutRefusedRow {
            jdbc.sql(
                """
                INSERT INTO topic_candidates AS c
                    (id, channel_id, question, question_hash, memo,
                     score_version, score_components, known_points, known_maximum)
                VALUES (:id, :channelId, :question, :questionHash, :memo,
                        :scoreVersion, CAST(:components AS jsonb), :points, :maximum)
                ON CONFLICT (channel_id, question_hash) DO UPDATE SET memo = COALESCE(c.memo, EXCLUDED.memo)
                RETURNING c.id
                """,
            )
                .param("id", id)
                .param("channelId", channelId)
                .param("question", question)
                .param("questionHash", questionHash)
                .param("memo", memo)
                .score(score)
                .query { rs, _ -> rs.uuid("id") }
                .single()
        }

    override fun knownItems(channelId: UUID, sourceId: UUID, itemHashes: Collection<String>): Set<String> {
        if (itemHashes.isEmpty()) return emptySet()
        return jdbc
            .sql(
                """
                SELECT item_hash FROM discovery_signals
                WHERE channel_id = :channelId AND source_id = :sourceId AND item_hash IN (:itemHashes)
                """,
            )
            .param("channelId", channelId)
            .param("sourceId", sourceId)
            .param("itemHashes", itemHashes)
            .query { rs, _ -> rs.getString("item_hash") }
            .list().toSet()
    }

    override fun insertSignal(channelId: UUID, candidateId: UUID, signal: NewSignal) {
        withoutRefusedRow {
            jdbc.sql(
                """
                INSERT INTO discovery_signals
                    (id, channel_id, candidate_id, kind, source_id, item_hash, title, link, published_at, ratings, created_by)
                VALUES (:id, :channelId, :candidateId, :kind, :sourceId, :itemHash, :title, :link, :publishedAt,
                        CAST(:ratings AS jsonb), :createdBy)
                ON CONFLICT (channel_id, source_id, item_hash) DO NOTHING
                """,
            )
                .param("id", UUID.randomUUID())
                .param("channelId", channelId)
                .param("candidateId", candidateId)
                .param("kind", signal.kind.name)
                .param("sourceId", signal.sourceId)
                .param("itemHash", signal.itemHash)
                .param("title", signal.question)
                .param("link", signal.link)
                .param("publishedAt", signal.publishedAt?.atOffset(ZoneOffset.UTC))
                .param("ratings", signal.ratings.ifEmpty { null }?.let(json::writeValueAsString))
                .param("createdBy", signal.createdBy)
                .update()
        }
    }

    override fun findEvidence(candidateId: UUID): ScoreEvidence {
        val ratings = jdbc
            .sql(
                """
                SELECT ratings FROM discovery_signals WHERE candidate_id = :candidateId AND ratings IS NOT NULL
                ORDER BY observed_at, id
                """,
            )
            .param("candidateId", candidateId)
            .query { rs, _ -> rs.ratings() }
            .list()
        // 보관했다가 다시 등록한 주소는 한 곳이다
        val feeds = jdbc
            .sql(
                """
                SELECT count(DISTINCT s.url_hash) FROM discovery_signals g JOIN topic_sources s ON s.id = g.source_id
                WHERE g.candidate_id = :candidateId
                """,
            )
            .param("candidateId", candidateId)
            .query(Int::class.java).single()
        // 같은 항목은 뒤의 것이 이긴다
        return ScoreEvidence(ratings.fold(emptyMap()) { latest, next -> latest + next }, feeds)
    }

    override fun saveScore(candidateId: UUID, score: Score) {
        jdbc.sql(
            """
            UPDATE topic_candidates
            SET score_version = :scoreVersion, score_components = CAST(:components AS jsonb),
                known_points = :points, known_maximum = :maximum, updated_at = now()
            WHERE id = :id
            """,
        )
            .param("id", candidateId)
            .score(score)
            .update()
    }

    override fun findByMember(candidateId: UUID, userId: UUID): TopicCandidate? = jdbc
        .sql(
            """
            SELECT c.* FROM topic_candidates c
            JOIN channel_members m ON m.channel_id = c.channel_id AND m.user_id = :userId
            WHERE c.id = :candidateId
            """,
        )
        .param("candidateId", candidateId)
        .param("userId", userId)
        .query { rs, _ -> rs.toCandidate() }
        .optional().getOrNull()

    override fun findByChannel(
        channelId: UUID, status: CandidateStatus?, after: CandidatePosition?, limit: Int,
    ): List<TopicCandidate> {
        val from = after ?: START
        return jdbc
            .sql(
                """
                SELECT * FROM topic_candidates
                WHERE channel_id = :channelId AND status IN (:statuses)
                  AND (rank_points < :afterRank
                       OR rank_points = :afterRank AND (created_at, id) > (:afterCreatedAt, :afterId))
                ORDER BY rank_points DESC, created_at, id
                LIMIT :limit
                """,
            )
            .param("channelId", channelId)
            .param("statuses", (status?.let(::listOf) ?: CandidateStatus.entries).map { it.name })
            .param("afterRank", from.rankPoints)
            .param("afterCreatedAt", from.createdAt.atOffset(ZoneOffset.UTC))
            .param("afterId", from.id)
            .param("limit", limit)
            .query { rs, _ -> rs.toCandidate() }
            .list()
    }

    override fun findSignals(candidateId: UUID, limit: Int): List<Signal> = jdbc
        .sql(
            """
            SELECT g.id, g.kind, g.source_id, s.name AS source_name, g.title, g.link, g.published_at, g.ratings, g.observed_at
            FROM discovery_signals g LEFT JOIN topic_sources s ON s.id = g.source_id
            WHERE g.candidate_id = :candidateId
            ORDER BY g.observed_at DESC, g.id
            LIMIT :limit
            """,
        )
        .param("candidateId", candidateId)
        .param("limit", limit)
        .query { rs, _ ->
            Signal(
                id = rs.uuid("id"),
                kind = SignalKind.valueOf(rs.getString("kind")),
                sourceId = rs.getObject("source_id", UUID::class.java),
                sourceName = rs.getString("source_name"),
                title = rs.getString("title"),
                link = rs.getString("link"),
                publishedAt = rs.instantOrNull("published_at"),
                ratings = rs.ratings(),
                observedAt = rs.instant("observed_at"),
            )
        }
        .list()

    override fun lock(candidateId: UUID): TopicCandidate = jdbc
        .sql("SELECT * FROM topic_candidates WHERE id = :id FOR UPDATE")
        .param("id", candidateId)
        .query { rs, _ -> rs.toCandidate() }
        .single()

    override fun findTopOpen(channelId: UUID, limit: Int): List<UUID> = jdbc
        .sql(
            """
            SELECT id FROM topic_candidates WHERE channel_id = :channelId AND status = 'OPEN'
            ORDER BY rank_points DESC, created_at, id
            LIMIT :limit
            """,
        )
        .param("channelId", channelId)
        .param("limit", limit)
        .query { rs, _ -> rs.uuid("id") }
        .list()

    override fun lockOpen(candidateIds: List<UUID>): List<TopicCandidate> = jdbc
        .sql("SELECT * FROM topic_candidates WHERE id IN (:ids) AND status = 'OPEN' ORDER BY question_hash FOR UPDATE")
        .param("ids", candidateIds)
        .query { rs, _ -> rs.toCandidate() }
        .list()

    override fun select(candidateId: UUID, topicId: UUID, selectedBy: UUID?, runId: UUID?): TopicCandidate = jdbc
        .sql(
            """
            UPDATE topic_candidates
            SET status = 'SELECTED', topic_id = :topicId, selected_at = now(), selected_by = :selectedBy,
                selected_run_id = :runId, updated_at = now()
            WHERE id = :id
            RETURNING *
            """,
        )
        .param("id", candidateId)
        .param("topicId", topicId)
        .param("selectedBy", selectedBy)
        .param("runId", runId)
        .query { rs, _ -> rs.toCandidate() }
        .single()

    override fun changeStatus(candidateId: UUID, status: CandidateStatus): TopicCandidate = jdbc
        .sql("UPDATE topic_candidates SET status = :status, updated_at = now() WHERE id = :id RETURNING *")
        .param("id", candidateId)
        .param("status", status.name)
        .query { rs, _ -> rs.toCandidate() }
        .single()

    /**
     * 콘텐츠가 있는지 후보마다 묻지 않고 한 문장으로 센다. 나눠 세면 그 사이 생긴 콘텐츠가 두 번 세이거나 빠진다.
     * 후보 쪽은 보관한 콘텐츠도 있는 것으로 본다. 빼면 보관한 만큼 후보로 다시 세인다.
     */
    override fun countWaiting(channelId: UUID, contentStates: Set<ContentState>): Int = jdbc
        .sql(
            """
            SELECT (SELECT count(*) FROM contents
                    WHERE channel_id = :channelId AND state IN (:states) AND archived_at IS NULL)
                + (SELECT count(*) FROM topic_candidates c
                   WHERE c.channel_id = :channelId AND c.status = 'SELECTED'
                     AND NOT EXISTS (SELECT 1 FROM contents WHERE topic_id = c.topic_id))
            """,
        )
        .param("channelId", channelId)
        .param("states", contentStates.map { it.name })
        .query(Int::class.java).single()

    /** 확인하지 못한 항목은 0 이 아니라 null 로 적는다. */
    private fun JdbcClient.StatementSpec.score(score: Score) = param("scoreVersion", score.version)
        .param("components", json.writeValueAsString(score.components))
        .param("points", score.points)
        .param("maximum", score.knownMaximum)

    private fun ResultSet.ratings(): Map<ScoreItem, Int> = getString("ratings")
        ?.let { json.readValue(it, object : TypeReference<Map<ScoreItem, Int>>() {}) }.orEmpty()

    private fun ResultSet.toCandidate() = TopicCandidate(
        id = uuid("id"),
        channelId = uuid("channel_id"),
        question = getString("question"),
        memo = getString("memo"),
        status = CandidateStatus.valueOf(getString("status")),
        score = toScore(),
        rankPoints = getInt("rank_points"),
        topicId = getObject("topic_id", UUID::class.java),
        selectedAt = instantOrNull("selected_at"),
        createdAt = instant("created_at"),
        updatedAt = instant("updated_at"),
    )

    private fun ResultSet.toScore(): Score {
        val saved = json.readTree(getString("score_components"))
        return Score(
            getString("score_version"),
            ScoreItem.entries.associateWith { item ->
                val component = saved.required(item.name)
                val points = component.required("points")
                ScoreComponent(points.takeUnless { it.isNull }?.intValue(), component.required("reason").stringValue())
            },
        )
    }
}
