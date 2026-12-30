package foundry.domainlayer.content.adapter.out.persistence

import foundry.domainlayer.channel.domain.model.VideoTool
import foundry.domainlayer.content.application.port.out.SceneToolStore
import foundry.domainlayer.content.application.port.out.ToolChoice
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.util.UUID

@Repository
class JdbcSceneToolStore(private val jdbc: JdbcClient) : SceneToolStore {
    override fun find(sceneId: UUID): ToolChoice? = jdbc
        .sql("SELECT tool, version FROM scene_video_tools WHERE scene_id = ?")
        .param(sceneId)
        .query { rs, _ -> ToolChoice(VideoTool.valueOf(rs.getString("tool")), rs.getInt("version")) }
        .list().singleOrNull()

    override fun save(sceneId: UUID, tool: VideoTool) {
        jdbc.sql(
            """
            INSERT INTO scene_video_tools (scene_id, tool, version) VALUES (?, ?, 1)
            ON CONFLICT (scene_id) DO UPDATE SET tool = EXCLUDED.tool, version = scene_video_tools.version + 1
            """,
        ).params(sceneId, tool.name).update()
    }
}
