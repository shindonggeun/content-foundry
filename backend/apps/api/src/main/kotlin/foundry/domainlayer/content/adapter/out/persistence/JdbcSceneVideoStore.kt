package foundry.domainlayer.content.adapter.out.persistence

import foundry.domainlayer.channel.domain.model.VideoTool
import foundry.domainlayer.content.application.port.out.SceneVideoAsset
import foundry.domainlayer.content.application.port.out.SceneVideoStore
import foundry.domainlayer.content.domain.model.RevisionSceneVideos
import foundry.domainlayer.content.domain.model.SceneVideo
import foundry.domainlayer.content.domain.model.SceneVideoStatus
import foundry.global.persistence.uuid
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.util.UUID
import kotlin.jvm.optionals.getOrNull

@Repository
class JdbcSceneVideoStore(private val jdbc: JdbcClient) : SceneVideoStore {
    override fun findCurrentByMember(revisionId: UUID, userId: UUID): RevisionSceneVideos? {
        val rows = jdbc.sql(
            """
            SELECT c.version, s.id AS scene_id, s.seq, s.duration_ms,
                   v.asset_id, v.tool, v.visible_watermark, v.width, v.height, v.duration_ms AS video_duration_ms
            FROM content_revisions r
            JOIN contents c ON c.channel_id = r.channel_id AND c.id = r.content_id AND c.current_revision_id = r.id
            JOIN channel_members m ON m.channel_id = c.channel_id AND m.user_id = :userId
            JOIN scenes s ON s.channel_id = r.channel_id AND s.revision_id = r.id
            LEFT JOIN scene_videos v ON v.channel_id = s.channel_id AND v.scene_id = s.id
            WHERE r.id = :revisionId
            ORDER BY s.seq
            """,
        ).param("revisionId", revisionId).param("userId", userId)
            .query { rs, _ ->
                rs.getInt("version") to
                    SceneVideoStatus(rs.uuid("scene_id"), rs.getInt("seq"), rs.getInt("duration_ms"), rs.toVideo())
            }.list()
        return rows.firstOrNull()?.let { RevisionSceneVideos(revisionId, it.first, rows.map { row -> row.second }) }
    }

    override fun findAsset(channelId: UUID, assetId: UUID): SceneVideoAsset? = jdbc.sql(
        """
        SELECT kind = 'VIDEO' AND status = 'READY' AS ready_video, duration_ms
        FROM assets WHERE channel_id = ? AND id = ?
        """,
    ).params(channelId, assetId)
        .query { rs, _ ->
            SceneVideoAsset(rs.getBoolean("ready_video"), rs.getObject("duration_ms", Int::class.javaObjectType))
        }.optional().getOrNull()

    override fun requireActiveTarget(channelId: UUID, contentId: UUID) {
        jdbc.sql("SELECT require_active_target(?, ?)").params(channelId, contentId).query { _, _ -> Unit }.single()
    }

    override fun save(channelId: UUID, sceneId: UUID, video: SceneVideo) {
        val changed = jdbc.sql(
            """
            INSERT INTO scene_videos (channel_id, scene_id, asset_id, tool, visible_watermark, width, height, duration_ms)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (scene_id) DO UPDATE SET
                asset_id = EXCLUDED.asset_id, tool = EXCLUDED.tool, visible_watermark = EXCLUDED.visible_watermark,
                width = EXCLUDED.width, height = EXCLUDED.height, duration_ms = EXCLUDED.duration_ms
            WHERE scene_videos.channel_id = EXCLUDED.channel_id
            """,
        ).params(
            channelId, sceneId, video.assetId, video.tool.name, video.visibleWatermark,
            video.width, video.height, video.durationMs,
        ).update()
        check(changed == 1)
    }

    override fun delete(channelId: UUID, sceneId: UUID) {
        val changed = jdbc.sql("DELETE FROM scene_videos WHERE channel_id = ? AND scene_id = ?")
            .params(channelId, sceneId).update()
        check(changed == 1)
    }

    private fun ResultSet.toVideo() = getObject("asset_id", UUID::class.java)?.let { assetId ->
        SceneVideo(
            assetId,
            VideoTool.valueOf(getString("tool")),
            getBoolean("visible_watermark"),
            getInt("width"),
            getInt("height"),
            getInt("video_duration_ms"),
        )
    }
}
