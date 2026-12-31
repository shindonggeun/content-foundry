package foundry.domainlayer.render.domain.model

import foundry.domainlayer.asset.domain.model.AssetKind
import foundry.domainlayer.asset.domain.model.RightsStatus
import foundry.domainlayer.provider.domain.model.SourceMode
import foundry.domainlayer.storage.domain.model.FinalKey
import foundry.global.hash.sha256Hex
import java.util.UUID

/** `contracts/timeline.schema.json` 의 길이 상한과 같다. */
private const val MAX_FILE_NAME = 80
private val FILE_NAME = Regex("[a-z0-9][a-z0-9-]*\\.[a-z0-9]{2,4}")

/**
 * 완성본 하나를 만드는 조건. 두 JSON 은 저장한 글자 그대로 실행기에 넘긴다.
 * @param renderKey 같은 채널에서 완성본을 가르는 값. 다시 실행해도 같아야 앞 실행이 저장한 파일을 찾는다. 화면이나 검사를 바꾼
 * 배포 뒤에도 앞의 영상을 쓰므로 실행기의 버전을 넣는다. 최종 위치는 지울 수 없어, 빠뜨리면 새 검사를 통과하지 못한 자리를
 * 다시 쓸 수 없다
 */
class RenderRequest(
    val channelId: UUID,
    val renderKey: String,
    val timelineJson: String,
    val soundPlanJson: String? = null,
) {
    val timelineSha256 = sha256Hex(timelineJson.toByteArray())

    /** 계산을 바꾸면 앞 실행이 저장한 완성본을 찾지 못하고 다시 인코딩한다. */
    val assetId: UUID = UUID.nameUUIDFromBytes(
        "final-render-asset-v1:$channelId:$renderKey:$timelineSha256:${soundPlanJson?.let { sha256Hex(it.toByteArray()) }.orEmpty()}"
            .toByteArray(),
    )

    init {
        require(renderKey.isNotBlank()) { "renderKey 가 비었습니다" }
    }
}

/** 렌더에 쓰는 확정한 파일. */
class RenderInput(
    val assetId: UUID,
    val kind: AssetKind,
    val objectKey: FinalKey,
    val sha256: String,
    val sizeBytes: Long,
    val durationMs: Int?,
    val sourceMode: SourceMode,
    val rightsStatus: RightsStatus,
) {
    val extension: String get() = objectKey.extension

    fun withRights(rightsStatus: RightsStatus) =
        RenderInput(assetId, kind, objectKey, sha256, sizeBytes, durationMs, sourceMode, rightsStatus)
}

/** 작업 폴더 밖을 가리킬 수 없는 이름만 받는다. */
fun isRenderInputName(name: String) = name.length <= MAX_FILE_NAME && FILE_NAME.matches(name)

/** 검사를 통과한 완성본. [recordJson] 은 실행기가 남긴 기록의 원문이다. */
class RenderedVideo(val sha256: String, val sizeBytes: Long, val durationMs: Int, val recordJson: String)
