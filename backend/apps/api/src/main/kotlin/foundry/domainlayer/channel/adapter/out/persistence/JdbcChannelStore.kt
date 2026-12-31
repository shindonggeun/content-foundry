package foundry.domainlayer.channel.adapter.out.persistence

import foundry.domainlayer.channel.application.port.out.Channel
import foundry.domainlayer.channel.application.port.out.ChannelNameStore
import foundry.domainlayer.channel.application.port.out.ChannelStore
import foundry.domainlayer.channel.application.port.out.MemberChannel
import foundry.domainlayer.channel.application.port.out.NewChannel
import foundry.domainlayer.channel.domain.model.ChannelRole
import foundry.global.persistence.instant
import foundry.global.persistence.instantOrNull
import foundry.global.persistence.uuid
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.util.UUID
import kotlin.jvm.optionals.getOrNull

private const val COLUMNS = "id, slug, name, locale, zone_id, created_at, archived_at"

/** `channels`, `channel_members` */
@Repository
class JdbcChannelStore(private val jdbc: JdbcClient) : ChannelStore, ChannelNameStore {
    override fun insert(id: UUID, channel: NewChannel): Channel? = jdbc
        .sql(
            """
            INSERT INTO channels (id, slug, name, locale, zone_id) VALUES (:id, :slug, :name, :locale, :zoneId)
            ON CONFLICT (slug) DO NOTHING
            RETURNING $COLUMNS
            """,
        )
        .param("id", id)
        .param("slug", channel.slug)
        .param("name", channel.name)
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
        .query { rs, _ -> rs.role() }
        .optional().getOrNull()

    override fun findByMember(userId: UUID, after: String?, limit: Int): List<MemberChannel> =
        list(userId, after, limit, archived = false)

    override fun findArchivedByMember(userId: UUID, after: String?, limit: Int): List<MemberChannel> =
        list(userId, after, limit, archived = true)

    private fun list(userId: UUID, after: String?, limit: Int, archived: Boolean): List<MemberChannel> = jdbc
        .sql(
            """
            SELECT c.id, c.slug, c.name, c.locale, c.zone_id, c.created_at, c.archived_at, m.role
            FROM channel_members m JOIN channels c ON c.id = m.channel_id
            WHERE m.user_id = :userId AND c.slug > :after AND (c.archived_at IS NOT NULL) = :archived
            ORDER BY c.slug
            LIMIT :limit
            """,
        )
        .param("userId", userId)
        // 빈 문자열은 모든 slug 보다 앞이다
        .param("after", after.orEmpty())
        .param("archived", archived)
        .param("limit", limit)
        .query { rs, _ -> MemberChannel(rs.toChannel(), rs.role()) }
        .list()

    override fun lock(channelId: UUID): Channel? = jdbc
        .sql("SELECT $COLUMNS FROM channels WHERE id = :channelId FOR NO KEY UPDATE")
        .param("channelId", channelId)
        .query { rs, _ -> rs.toChannel() }
        .optional().getOrNull()

    override fun rename(channelId: UUID, name: String): Channel = jdbc
        .sql("UPDATE channels SET name = :name WHERE id = :channelId RETURNING $COLUMNS")
        .param("name", name)
        .param("channelId", channelId)
        .query { rs, _ -> rs.toChannel() }
        .single()

    private fun ResultSet.role() = ChannelRole.valueOf(getString("role"))

    private fun ResultSet.toChannel() = Channel(
        id = uuid("id"),
        slug = getString("slug"),
        name = getString("name"),
        locale = getString("locale"),
        zoneId = getString("zone_id"),
        createdAt = instant("created_at"),
        archivedAt = instantOrNull("archived_at"),
    )
}
