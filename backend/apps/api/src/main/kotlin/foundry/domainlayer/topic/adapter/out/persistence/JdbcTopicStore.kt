package foundry.domainlayer.topic.adapter.out.persistence

import foundry.domainlayer.topic.application.port.out.TopicStore
import foundry.domainlayer.topic.domain.model.NewTopic
import foundry.domainlayer.topic.domain.model.Topic
import foundry.domainlayer.topic.domain.model.TopicStatus
import foundry.global.persistence.instant
import foundry.global.persistence.uuid
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.util.UUID
import kotlin.jvm.optionals.getOrNull

/** `topics` */
@Repository
class JdbcTopicStore(private val jdbc: JdbcClient) : TopicStore {
    override fun insert(id: UUID, channelId: UUID, topic: NewTopic, status: TopicStatus): Topic = jdbc
        .sql(
            """
            INSERT INTO topics (id, channel_id, title, brief, status) VALUES (:id, :channelId, :title, :brief, :status)
            RETURNING id, channel_id, title, brief, status, created_at
            """,
        )
        .param("id", id)
        .param("channelId", channelId)
        .param("title", topic.title)
        .param("brief", topic.brief)
        .param("status", status.name)
        .query { rs, _ -> rs.toTopic() }
        .single()

    override fun findByMember(topicId: UUID, userId: UUID): Topic? = jdbc
        .sql(
            """
            SELECT t.id, t.channel_id, t.title, t.brief, t.status, t.created_at
            FROM topics t
            JOIN channel_members m ON m.channel_id = t.channel_id AND m.user_id = :userId
            WHERE t.id = :topicId
            """,
        )
        .param("topicId", topicId)
        .param("userId", userId)
        .query { rs, _ -> rs.toTopic() }
        .optional().getOrNull()

    override fun lock(channelId: UUID, topicId: UUID): Topic? = jdbc
        .sql(
            """
            SELECT id, channel_id, title, brief, status, created_at FROM topics
            WHERE channel_id = :channelId AND id = :topicId
            FOR UPDATE
            """,
        )
        .param("channelId", channelId)
        .param("topicId", topicId)
        .query { rs, _ -> rs.toTopic() }
        .optional().getOrNull()

    /** 콘텐츠 생성은 주제를 FOR SHARE 로 잠근다. 기다린 문장은 그 콘텐츠를 보지 못하므로 새 문장으로 확인한다. */
    override fun rejectUnused(topicId: UUID): Boolean {
        jdbc.sql("SELECT 1 FROM topics WHERE id = :topicId FOR UPDATE").param("topicId", topicId).query().singleRow()
        return jdbc
            .sql(
                """
                UPDATE topics SET status = :rejected
                WHERE id = :topicId AND NOT EXISTS (SELECT 1 FROM contents WHERE topic_id = :topicId)
                """,
            )
            .param("topicId", topicId)
            .param("rejected", TopicStatus.REJECTED.name)
            .update() == 1
    }

    private fun ResultSet.toTopic() = Topic(
        id = uuid("id"),
        channelId = uuid("channel_id"),
        title = getString("title"),
        brief = getString("brief"),
        status = TopicStatus.valueOf(getString("status")),
        createdAt = instant("created_at"),
    )
}
