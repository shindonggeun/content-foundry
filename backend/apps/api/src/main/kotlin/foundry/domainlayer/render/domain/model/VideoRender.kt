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
    /** 계산을 바꾸면 앞 실행이 저장한 완성본을 찾지 못하고 다시 인코딩한다. */
    val assetId: UUID = UUID.nameUUIDFromBytes(
        "final-render-asset-v1:$channelId:$renderKey:${sha256Hex(timelineJson.toByteArray())}:${soundPlanJson?.let { sha256Hex(it.toByteArray()) }.orEmpty()}"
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

    /** 앱이 고른 파일을 작업 폴더에 넣는 이름. 타임라인에도 이 이름으로 적는다. */
    val fileName: String get() = renderFileName(assetId, extension)

    fun withRights(rightsStatus: RightsStatus) =
        RenderInput(assetId, kind, objectKey, sha256, sizeBytes, durationMs, sourceMode, rightsStatus)
}

internal fun renderFileName(assetId: UUID, extension: String) = "$assetId.$extension"

/** 작업 폴더 밖을 가리킬 수 없는 이름만 받는다. */
fun isRenderInputName(name: String) = name.length <= MAX_FILE_NAME && FILE_NAME.matches(name)

/**
 * 검사를 통과한 완성본.
 * @param timelineSha256 소리 계획까지 적용한 타임라인의 해시. 계획이 없으면 보낸 글자의 해시다
 * @param recordJson 실행기가 남긴 기록의 원문
 */
class RenderedVideo(
    val sha256: String, val sizeBytes: Long, val durationMs: Int, val timelineSha256: String, val recordJson: String,
)

/** 완성본에 배경 음악을 넣었는지와 넣지 않은 이유. 완성본의 기록에 남는다. */
enum class MusicUse {
    INCLUDED,

    /** 권리가 유효하고 영상보다 긴 음악이 채널에 없다. */
    NO_USABLE_TRACK,

    /** 등록한 소리 파일이 없거나, 풀 수 없거나, 길이가 적은 값과 다르다. 효과음도 넣지 않는다. */
    SOUND_FILE_UNUSABLE,

    /** 소리를 더하면 최대 음량을 넘는다. 효과음도 넣지 않는다. */
    PEAK_TOO_HIGH,

    /** 음악을 낮춰도 목소리를 가린다. */
    UNDER_VOICE,

    /** 목소리의 음량을 재지 못해 음악을 맞출 수 없다. */
    VOICE_NOT_MEASURED,
}
