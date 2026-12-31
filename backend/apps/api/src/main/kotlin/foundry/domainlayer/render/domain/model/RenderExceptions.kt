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

/** 같은 입력이면 다시 해도 같다. [reason] 에는 대본 문구가 섞일 수 있어 메시지에 넣지 않는다. */
class RenderRejectedException(val stage: RejectedStage, val reason: String) : RenderException("렌더가 거절됐습니다: $stage")

/** 실행기가 이유를 남기지 않고 끝났거나 결과를 믿을 수 없다. */
class RenderFailedException(message: String, cause: Throwable? = null) : RenderException(message, cause)
