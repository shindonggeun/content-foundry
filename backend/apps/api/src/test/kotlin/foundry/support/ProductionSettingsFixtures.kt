package foundry.support

import foundry.domainlayer.channel.domain.model.ProductionMode
import foundry.domainlayer.channel.domain.model.ProductionSettingsValues
import tools.jackson.databind.node.ObjectNode

/** `docs/contracts.md` 에 적은 기본값. */
val defaultSettings = ProductionSettingsValues(
    voiceId = null,
    captionPresetId = "default",
    targetDurationSeconds = 45,
    targetSceneCount = 8,
    productionModePriority = listOf(ProductionMode.IMAGE_CENTRIC),
    discoveryTime = null,
    dailyTopicCount = 1,
    defaultPublishTime = null,
)

/** 기본값에서 [changes] 의 필드만 바꾼 요청 본문. */
fun settingsBody(changes: String = "{}"): ObjectNode {
    val body = Contracts.json.readTree(
        """
        {"voiceId":null,"captionPresetId":"default","targetDurationSeconds":45,"targetSceneCount":8,
         "productionModePriority":["IMAGE_CENTRIC"],"discoveryTime":null,"dailyTopicCount":1,"defaultPublishTime":null}
        """,
    ) as ObjectNode
    return body.setAll(Contracts.json.readTree(changes) as ObjectNode) as ObjectNode
}
