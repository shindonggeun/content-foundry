package foundry.domainlayer.prompt.adapter.out.persistence

import foundry.domainlayer.prompt.application.port.out.WritingStyleStore
import foundry.domainlayer.prompt.domain.model.WritingStyle
import foundry.domainlayer.prompt.domain.model.WritingStyleValues
import foundry.global.persistence.instant
import foundry.global.persistence.uuid
import foundry.global.persistence.withoutRefusedRow
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.util.UUID
import kotlin.jvm.optionals.getOrNull

/** `channel_writing_styles` */
@Repository
class JdbcWritingStyleStore(private val jdbc: JdbcClient) : WritingStyleStore {
    override fun findCurrent(channelId: UUID): WritingStyle? = jdbc
        .sql("SELECT * FROM channel_writing_styles WHERE channel_id = :channelId ORDER BY version DESC LIMIT 1")
        .param("channelId", channelId)
        .query { rs, _ -> rs.toStyle() }
        .optional().getOrNull()

    /** 다른 트랜잭션이 같은 버전을 쓰는 중이면 끝날 때까지 기다린다. */
    override fun insert(channelId: UUID, version: Int, values: WritingStyleValues, actorId: UUID): WritingStyle? =
        withoutRefusedRow {
            jdbc
                .sql(
                    """
                    INSERT INTO channel_writing_styles (channel_id, version, tone, audience, avoid, created_by)
                    VALUES (:channelId, :version, :tone, :audience, :avoid, :actorId)
                    ON CONFLICT (channel_id, version) DO NOTHING
                    RETURNING *
                    """,
                )
                .param("channelId", channelId)
                .param("version", version)
                .param("tone", values.tone)
                .param("audience", values.audience)
                .param("avoid", values.avoid.toTypedArray())
                .param("actorId", actorId)
                .query { rs, _ -> rs.toStyle() }
                .optional().getOrNull()
        }

    private fun ResultSet.toStyle() = WritingStyle(
        channelId = uuid("channel_id"),
        version = getInt("version"),
        values = WritingStyleValues(
            tone = getString("tone"),
            audience = getString("audience"),
            avoid = (getArray("avoid").array as Array<*>).map { it as String },
        ),
        updatedAt = instant("created_at"),
    )
}
