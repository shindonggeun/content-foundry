package foundry.domainlayer.channel.adapter.out.persistence

import foundry.domainlayer.channel.application.port.out.Channel
import foundry.domainlayer.channel.application.port.out.ChannelStore
import foundry.domainlayer.channel.application.port.out.NewChannel
import foundry.domainlayer.channel.domain.model.ChannelRole
import foundry.global.persistence.instant
import foundry.global.persistence.uuid
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.util.UUID
import kotlin.jvm.optionals.getOrNull

/** `channels`, `channel_members` */
@Repository
class JdbcChannelStore(private val jdbc: JdbcClient) : ChannelStore {
    override fun insert(id: UUID, channel: NewChannel): Channel? = jdbc
        .sql(
            """
            INSERT INTO channels (id, slug, locale, zone_id) VALUES (:id, :slug, :locale, :zoneId)
            ON CONFLICT (slug) DO NOTHING
            RETURNING id, slug, locale, zone_id, created_at
            """,
        )
        .param("id", id)
        .param("slug", channel.slug)
        .param("locale", channel.locale)
        .param("zoneId", channel.zoneId)
        .query { rs, _ -> rs.toChannel() }
        .optional().getOrNull()

    override fun addMember(channelId: UUID, userId: UUID, role: ChannelRole) {
        jdbc.sql("INSERT INTO channel_members (channel_id, user_id, role) VALUES (:channelId, :userId, :role)")
            .param("channelId", channelId)
            .param("userId", userId)
            .param("role", role.name)
            .update()
    }

    override fun roleOf(channelId: UUID, userId: UUID): ChannelRole? = jdbc
        .sql("SELECT role FROM channel_members WHERE channel_id = :channelId AND user_id = :userId")
        .param("channelId", channelId)
        .param("userId", userId)
        .query { rs, _ -> ChannelRole.valueOf(rs.getString("role")) }
        .optional().getOrNull()

    override fun findByMember(userId: UUID, after: String?, limit: Int): List<Channel> = jdbc
        .sql(
            """
            SELECT c.id, c.slug, c.locale, c.zone_id, c.created_at
            FROM channel_members m JOIN channels c ON c.id = m.channel_id
            WHERE m.user_id = :userId AND c.slug > :after
            ORDER BY c.slug
            LIMIT :limit
            """,
        )
        .param("userId", userId)
        // 빈 문자열은 모든 slug 보다 앞이다
        .param("after", after.orEmpty())
        .param("limit", limit)
        .query { rs, _ -> rs.toChannel() }
        .list()

    private fun ResultSet.toChannel() = Channel(
        id = uuid("id"),
        slug = getString("slug"),
        locale = getString("locale"),
        zoneId = getString("zone_id"),
        createdAt = instant("created_at"),
    )
}
