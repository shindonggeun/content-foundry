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

/**
 * 줄 음성 작업의 ID. [round] 는 같은 승인과 문구로 앞서 만든 작업의 수다. 트랙이 달라도 문구가 같으면 같은 ID 라, `jobs` 의
 * 업무 키가 구별하지 못하는 중복을 기본 키가 막는다. 계산을 바꾸면 이미 만든 작업을 찾지 못하고 다시 만든다.
 */
fun narrationJobId(channelId: UUID, approvalId: UUID, lineKey: String, round: Int): UUID =
    UUID.nameUUIDFromBytes("narration-job-v1:$channelId:$approvalId:$lineKey:$round".toByteArray())
