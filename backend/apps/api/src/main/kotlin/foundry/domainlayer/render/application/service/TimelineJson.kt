package foundry.domainlayer.render.application.service

import foundry.domainlayer.render.domain.model.FinalTimeline
import tools.jackson.databind.json.JsonMapper

private const val WIDTH = 1080
private const val HEIGHT = 1920
private const val FPS = 30

private val json = JsonMapper.builder().build()

/** `contracts/timeline.schema.json`. 완성본의 자리를 이 글자의 해시로 정하므로, 같은 배치는 언제나 같은 글자가 되어야 한다. */
fun FinalTimeline.toJson(): String = json.writeValueAsString(
    linkedMapOf(
        "schemaVersion" to 1,
        "captionPresetId" to captionPresetId,
        "target" to linkedMapOf("width" to WIDTH, "height" to HEIGHT, "fps" to FPS, "durationMs" to durationMs),
        "assets" to files.map {
            fields(
                "id" to "${it.assetId}", "kind" to it.kind.name, "file" to "${it.assetId}.${it.extension}", "sha256" to it.sha256,
                "durationMs" to it.durationMs, "rightsStatus" to it.rightsStatus.name,
            )
        },
        "tracks" to linkedMapOf(
            "scenes" to scenes.map {
                fields(
                    "startMs" to it.startMs, "endMs" to it.endMs, "assetId" to "${it.assetId}",
                    // 목소리는 운영자가 들은 크기 그대로 쓴다
                    "sourceAudio" to if (it.usesClipVoice) mapOf("gainDb" to 0) else null,
                )
            },
            "captions" to captions.map {
                fields("startMs" to it.startMs, "endMs" to it.endMs, "text" to it.text, "voiceAssetId" to it.voiceAssetId?.toString())
            },
        ),
    ),
)

/** 값이 없는 필드는 적지 않는다. 형식이 null 을 받지 않는다. */
private fun fields(vararg entries: Pair<String, Any?>): Map<String, Any?> = linkedMapOf(*entries).filterValues { it != null }
