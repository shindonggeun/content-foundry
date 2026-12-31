package foundry.domainlayer.production.adapter.out.persistence

import foundry.domainlayer.channel.domain.model.VideoTool
import foundry.domainlayer.production.application.port.out.ProductionSources
import foundry.domainlayer.production.application.port.out.ReviewedContent
import foundry.domainlayer.production.domain.model.ProductionScene
import foundry.domainlayer.production.domain.model.ReviewedTopic
import foundry.domainlayer.production.domain.model.SceneClip
import foundry.domainlayer.topic.domain.model.TopicStatus
import foundry.global.persistence.uuid
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.util.UUID
import kotlin.jvm.optionals.getOrNull

/**
 * content 의 `contents`, `revision_claim_sets`, `scenes`, `scene_videos` 와 topic 의 `topics` 를 읽고 `contents` 를 잠근다.
 * 쓰지는 않는다. 두 도메인이 여는 조회는 로그인한 멤버를 조건으로 읽어 worker 가 부를 수 없다.
 */
@Repository
class JdbcProductionSources(private val jdbc: JdbcClient) : ProductionSources {
    /** `ContentStore.lock` 과 같은 잠금이라 편집, 대본 결정, 영상 연결을 막는다. 콘텐츠를 FK 로 가리키는 INSERT 는 막지 않는다. */
    override fun lockContent(channelId: UUID, contentId: UUID): UUID? = jdbc
        .sql("SELECT topic_id FROM contents WHERE channel_id = :channelId AND id = :contentId FOR NO KEY UPDATE")
        .param("channelId", channelId)
        .param("contentId", contentId)
        .query { rs, _ -> rs.uuid("topic_id") }
        .optional().getOrNull()

    override fun findContent(channelId: UUID, contentId: UUID): ReviewedContent? = jdbc
        .sql(
            """
            SELECT t.id AS topic_id, t.title, t.brief, t.status, c.current_revision_id,
                   (SELECT k.research_revision FROM revision_claim_sets k WHERE k.revision_id = c.current_revision_id
                    ORDER BY k.set_no DESC LIMIT 1) AS linked_research
            FROM contents c
            JOIN topics t ON t.channel_id = c.channel_id AND t.id = c.topic_id
            WHERE c.channel_id = :channelId AND c.id = :contentId
            """,
        )
        .param("channelId", channelId)
        .param("contentId", contentId)
        .query { rs, _ ->
            ReviewedContent(
                topic = ReviewedTopic(
                    rs.uuid("topic_id"), rs.getString("title"), rs.getString("brief"), TopicStatus.valueOf(rs.getString("status")),
                ),
                revisionId = rs.getObject("current_revision_id", UUID::class.java),
                linkedResearch = rs.getObject("linked_research", Int::class.javaObjectType),
            )
        }
        .optional().getOrNull()

    override fun findScenes(channelId: UUID, revisionId: UUID): List<ProductionScene> = jdbc
        .sql(
            """
            SELECT s.id, s.seq, s.duration_ms, s.caption, s.narration, s.image_prompt, s.video_prompt,
                   v.asset_id, v.voice_checked_asset_id IS NOT DISTINCT FROM v.asset_id AS voice_checked, v.tool,
                   v.visible_watermark, v.width, v.height, v.duration_ms AS clip_duration_ms
            FROM scenes s
            LEFT JOIN scene_videos v ON v.channel_id = s.channel_id AND v.scene_id = s.id
            WHERE s.channel_id = :channelId AND s.revision_id = :revisionId
            ORDER BY s.seq
            """,
        )
        .param("channelId", channelId)
        .param("revisionId", revisionId)
        .query { rs, _ ->
            ProductionScene(
                id = rs.uuid("id"),
                seq = rs.getInt("seq"),
                approvedMs = rs.getInt("duration_ms"),
                caption = rs.getString("caption"),
                narration = rs.getString("narration"),
                clip = rs.toClip(),
                imagePrompt = rs.getString("image_prompt"),
                videoPrompt = rs.getString("video_prompt"),
            )
        }
        .list()

    /** 연결이 없으면 LEFT JOIN 이 모든 컬럼을 NULL 로 채운다. */
    private fun ResultSet.toClip(): SceneClip? = getObject("asset_id", UUID::class.java)?.let {
        SceneClip(
            assetId = it,
            voiceChecked = getBoolean("voice_checked"),
            tool = VideoTool.valueOf(getString("tool")),
            visibleWatermark = getBoolean("visible_watermark"),
            width = getInt("width"),
            height = getInt("height"),
            durationMs = getInt("clip_duration_ms"),
        )
    }
}
