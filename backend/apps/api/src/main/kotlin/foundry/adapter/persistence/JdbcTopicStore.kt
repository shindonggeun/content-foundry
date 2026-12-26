package foundry.adapter.persistence

import foundry.application.topic.NewTopic
import foundry.application.topic.Topic
import foundry.application.topic.TopicStatus
import foundry.application.topic.TopicStore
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

    private fun ResultSet.toTopic() = Topic(
        id = uuid("id"),
        channelId = uuid("channel_id"),
        title = getString("title"),
        brief = getString("brief"),
        status = TopicStatus.valueOf(getString("status")),
        createdAt = instant("created_at"),
    )
}
