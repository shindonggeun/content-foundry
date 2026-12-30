package foundry.domainlayer.content.application.port.out

import foundry.domainlayer.channel.domain.model.VideoTool
import java.util.UUID

data class ToolChoice(val tool: VideoTool, val version: Int)

interface SceneToolStore {
    fun find(sceneId: UUID): ToolChoice?

    /** 콘텐츠를 잠근 뒤 호출한다. */
    fun save(sceneId: UUID, tool: VideoTool)
}
