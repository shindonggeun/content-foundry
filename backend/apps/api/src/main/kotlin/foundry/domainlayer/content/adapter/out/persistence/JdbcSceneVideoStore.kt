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

/**
 * 다시 만들 장면은 지금 연결이 없고 운영자가 푼 감사 기록이 있는 장면이다. 연결은 운영자가 풀 때만 지워지므로
 * 기록의 순서는 보지 않는다. `audit_log` 는 추가만 하는 테이블이라 기록이 뒤에 사라지지 않는다.
 * 새 revision 은 장면 ID 가 바뀌어 앞 revision 의 기록을 잇지 않는다.
 */
internal const val FIND_SCENE_VIDEOS_SQL = """
    SELECT c.channel_id, c.version, s.id AS scene_id, s.seq, s.duration_ms,
           v.asset_id, v.tool, v.visible_watermark, v.width, v.height, v.duration_ms AS video_duration_ms,
           v.audio_asset_id = v.asset_id AS has_audio, v.voice_checked_asset_id = v.asset_id AS voice_checked,
           v.scene_id IS NULL AND EXISTS (
               SELECT 1 FROM audit_log a
               WHERE a.entity_type = 'SCENE' AND a.entity_id = s.id AND a.channel_id = s.channel_id
                 AND a.action = 'SCENE_VIDEO_UNLINKED'
           ) AS remake
    FROM content_revisions r
    JOIN contents c ON c.channel_id = r.channel_id AND c.id = r.content_id AND c.current_revision_id = r.id
    JOIN channel_members m ON m.channel_id = c.channel_id AND m.user_id = :userId
    JOIN scenes s ON s.channel_id = r.channel_id AND s.revision_id = r.id
    LEFT JOIN scene_videos v ON v.channel_id = s.channel_id AND v.scene_id = s.id
    WHERE r.id = :revisionId
    ORDER BY s.seq
"""

@Repository
class JdbcSceneVideoStore(private val jdbc: JdbcClient) : SceneVideoStore {
    override fun findCurrentByMember(revisionId: UUID, userId: UUID): RevisionSceneVideos? {
        val rows = jdbc.sql(FIND_SCENE_VIDEOS_SQL)
            .param("revisionId", revisionId).param("userId", userId)
            .query { rs, _ ->
                val scene = SceneVideoStatus(
                    rs.uuid("scene_id"), rs.getInt("seq"), rs.getInt("duration_ms"), rs.toVideo(), rs.getBoolean("remake"),
                )
                Triple(rs.uuid("channel_id"), rs.getInt("version"), scene)
            }.list()
        return rows.firstOrNull()?.let { (channelId, version) ->
            RevisionSceneVideos(channelId, revisionId, version, rows.map { it.third })
        }
    }

    override fun findAsset(channelId: UUID, assetId: UUID): SceneVideoAsset? = jdbc.sql(
        """
        SELECT kind = 'VIDEO' AND status = 'READY' AS ready_video, duration_ms
        FROM assets WHERE channel_id = ? AND id = ?
        FOR KEY SHARE
        """,
    ).params(channelId, assetId)
        .query { rs, _ ->
            SceneVideoAsset(rs.getBoolean("ready_video"), rs.getObject("duration_ms", Int::class.javaObjectType))
        }.optional().getOrNull()

    override fun save(channelId: UUID, sceneId: UUID, video: SceneVideo) {
        val changed = jdbc.sql(
            """
            INSERT INTO scene_videos
                (channel_id, scene_id, asset_id, tool, visible_watermark, width, height, duration_ms,
                 audio_asset_id, voice_checked_asset_id)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (scene_id) DO UPDATE SET
                asset_id = EXCLUDED.asset_id, tool = EXCLUDED.tool, visible_watermark = EXCLUDED.visible_watermark,
                width = EXCLUDED.width, height = EXCLUDED.height, duration_ms = EXCLUDED.duration_ms,
                audio_asset_id = EXCLUDED.audio_asset_id, voice_checked_asset_id = EXCLUDED.voice_checked_asset_id
            WHERE scene_videos.channel_id = EXCLUDED.channel_id
            """,
        ).params(
            listOf(
                channelId, sceneId, video.assetId, video.tool.name, video.visibleWatermark,
                video.width, video.height, video.durationMs,
                video.assetId.takeIf { video.hasAudio }, video.assetId.takeIf { video.voiceChecked },
            ),
        ).update()
        check(changed == 1)
    }

    override fun delete(channelId: UUID, sceneId: UUID) {
        val changed = jdbc.sql("DELETE FROM scene_videos WHERE channel_id = ? AND scene_id = ?")
            .params(channelId, sceneId).update()
        check(changed == 1)
    }

    /** 소리의 기록은 파일을 가리킨다. 적은 적이 없거나(NULL) 이전 앱이 파일만 바꿨으면 false 로 읽힌다. */
    private fun ResultSet.toVideo() = getObject("asset_id", UUID::class.java)?.let { assetId ->
        SceneVideo(
            assetId,
            VideoTool.valueOf(getString("tool")),
            getBoolean("visible_watermark"),
            getInt("width"),
            getInt("height"),
            getInt("video_duration_ms"),
            getBoolean("has_audio"),
            getBoolean("voice_checked"),
        )
    }
}
