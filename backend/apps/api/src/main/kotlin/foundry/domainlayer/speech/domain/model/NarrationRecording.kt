package foundry.domainlayer.speech.domain.model

import java.util.UUID

/** 한 번 만든 줄 음성. 같은 채널에서 `line_key` 가 같은 모든 줄이 다시 쓴다. */
data class NarrationRecording(
    val id: UUID,
    val assetId: UUID,
    val voiceId: String,
    val spokenText: String,
    val durationMs: Int,
)

/**
 * 줄 음성 파일의 ID. 같은 줄이면 언제나 같아서, 파일만 저장하고 멈춘 실행의 음성을 다음 실행이 찾는다.
 * 계산을 바꾸면 찾지 못하고 다시 산다.
 */
fun narrationAssetId(channelId: UUID, lineKey: String): UUID =
    UUID.nameUUIDFromBytes("narration-asset-v1:$channelId:$lineKey".toByteArray())
