package foundry.domainlayer.discovery.adapter.out.persistence

import foundry.domainlayer.discovery.application.port.out.TopicSourceStore
import foundry.domainlayer.discovery.domain.model.TopicSource
import foundry.global.hash.sha256Hex
import foundry.global.persistence.instant
import foundry.global.persistence.instantOrNull
import foundry.global.persistence.uuid
import foundry.global.persistence.withoutRefusedRow
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.util.UUID
import kotlin.jvm.optionals.getOrNull

private const val SOURCE_COLUMNS = "s.id, s.channel_id, s.name, s.url, s.archived_at, s.created_at"

/** `topic_sources` */
@Repository
class JdbcTopicSourceStore(private val jdbc: JdbcClient) : TopicSourceStore {
    /** 없는 행은 잠글 수 없어 채널 행을 잠근다. 채널을 FK 로 가리키는 다른 테이블의 INSERT 는 막지 않는다. */
    override fun lockAndCount(channelId: UUID): Int {
        jdbc.sql("SELECT 1 FROM channels WHERE id = :channelId FOR NO KEY UPDATE")
            .param("channelId", channelId).query().singleRow()
        return jdbc.sql("SELECT count(*) FROM topic_sources WHERE channel_id = :channelId AND archived_at IS NULL")
            .param("channelId", channelId).query(Int::class.java).single()
    }

    override fun insert(id: UUID, channelId: UUID, name: String, url: String, createdBy: UUID): TopicSource? =
        withoutRefusedRow {
            jdbc.sql(
                """
                INSERT INTO topic_sources AS s (id, channel_id, name, url, url_hash, created_by)
                VALUES (:id, :channelId, :name, :url, :urlHash, :createdBy)
                ON CONFLICT (channel_id, url_hash) WHERE archived_at IS NULL DO NOTHING
                RETURNING $SOURCE_COLUMNS
                """,
            )
                .param("id", id)
                .param("channelId", channelId)
                .param("name", name)
                .param("url", url)
                .param("urlHash", sha256Hex(url.toByteArray()))
                .param("createdBy", createdBy)
                .query { rs, _ -> rs.toSource() }
                .optional().getOrNull()
        }

    override fun findActive(channelId: UUID): List<TopicSource> = jdbc
        .sql(
            """
            SELECT $SOURCE_COLUMNS FROM topic_sources s
            WHERE s.channel_id = :channelId AND s.archived_at IS NULL
            ORDER BY s.created_at, s.id
            """,
        )
        .param("channelId", channelId)
        .query { rs, _ -> rs.toSource() }
        .list()

    override fun findByMember(sourceId: UUID, userId: UUID): TopicSource? = jdbc
        .sql(
            """
            SELECT $SOURCE_COLUMNS FROM topic_sources s
            JOIN channel_members m ON m.channel_id = s.channel_id AND m.user_id = :userId
            WHERE s.id = :sourceId
            """,
        )
        .param("sourceId", sourceId)
        .param("userId", userId)
        .query { rs, _ -> rs.toSource() }
        .optional().getOrNull()

    override fun archive(sourceId: UUID): TopicSource? = jdbc
        .sql(
            """
            UPDATE topic_sources s SET archived_at = now() WHERE s.id = :sourceId AND s.archived_at IS NULL
            RETURNING $SOURCE_COLUMNS
            """,
        )
        .param("sourceId", sourceId)
        .query { rs, _ -> rs.toSource() }
        .optional().getOrNull()

    private fun ResultSet.toSource() = TopicSource(
        id = uuid("id"),
        channelId = uuid("channel_id"),
        name = getString("name"),
        url = getString("url"),
        archivedAt = instantOrNull("archived_at"),
        createdAt = instant("created_at"),
    )
}
