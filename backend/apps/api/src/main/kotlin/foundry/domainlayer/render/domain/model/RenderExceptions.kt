package foundry.domainlayer.render.domain.model

import java.time.Duration

/** 외부에 남긴 것이 없는 렌더 실패. 메시지에 대본이나 실행기의 출력을 넣지 않는다. */
sealed class RenderException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

class RenderTimeoutException(limit: Duration) : RenderException("렌더가 제한 시간 ${limit}을 넘었습니다")

class RenderMemoryExceededException(limitBytes: Long) : RenderException("렌더가 메모리 한도 ${limitBytes}바이트를 넘었습니다")

/** 시작할 공간이 모자라거나 작업 폴더에 쓰지 못했다. */
class RenderDiskFullException(message: String, cause: Throwable? = null) : RenderException(message, cause)

/** [INPUT] 은 렌더하기 전에 입력이, [CHECK] 는 만든 영상이 검사를 통과하지 못한 것이다. */
enum class RejectedStage { INPUT, CHECK }

/** 렌더가 거절한 이유. `workers/render/src/problems.ts` 와 같고, 뜻은 `docs/media-and-publication.md` 에 있다. */
enum class RenderProblemCode {
    INPUT_FILE_UNUSABLE, SCENE_VIDEO_SHORT, SCENE_VOICE_MISSING, SCENE_VOICE_CUT, VOICE_UNDER_MUSIC, CAPTION_OVERFLOW, TIMELINE_INVALID,
    VIDEO_SILENT, PEAK_TOO_HIGH, BLACK_SCREEN, OUTPUT_INVALID,
}

/**
 * @param sceneNo 1부터 센 장면 번호. 영상 전체의 문제거나 장면을 모르면 null
 * @param shortLu [RenderProblemCode.VOICE_UNDER_MUSIC] 에서 음악을 더 낮춰야 하는 크기. 재지 못했으면 null
 */
data class RenderProblem(val code: RenderProblemCode, val sceneNo: Int? = null, val shortLu: Double? = null) {
    override fun toString() = if (sceneNo == null) code.name else "$code(장면 $sceneNo)"
}

/** 같은 입력이면 다시 해도 같다. [reason] 에는 대본 문구가 섞일 수 있어 메시지에 넣지 않는다. */
class RenderRejectedException(
    val stage: RejectedStage, val reason: String, val problems: List<RenderProblem>, cause: Throwable? = null,
) : RenderException("렌더가 거절됐습니다: $stage ${problems.joinToString()}", cause)

/** 실행기가 이유를 남기지 않고 끝났거나 결과를 믿을 수 없다. */
class RenderFailedException(message: String, cause: Throwable? = null) : RenderException(message, cause)
