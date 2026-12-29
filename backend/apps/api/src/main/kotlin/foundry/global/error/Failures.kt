package foundry.global.error

/** 없거나, 호출자가 멤버가 아닌 채널의 자원. 둘을 구분할 수 있는 정보를 담지 않는다(ADR-020). */
class ResourceNotFoundException : RuntimeException("자원을 찾을 수 없습니다")

/** 존재는 알아도 되지만 이 행동의 권한이 없다. */
class ActionNotAllowedException : RuntimeException("이 행동의 권한이 없습니다")

/** 같은 멱등 키를 다른 요청에 썼다. */
class IdempotencyConflictException : RuntimeException("같은 멱등 키를 다른 요청에 썼습니다")

/** 형식은 맞지만 업무 규칙상 처리할 수 없다. [reasons] 는 입력 이름별 이유다. */
class UnprocessableRequestException(val reasons: Map<String, String>) :
    RuntimeException("처리할 수 없는 입력입니다: ${reasons.keys}")

/** 호출자가 읽은 뒤 대상이 바뀌었다. */
class VersionConflictException : RuntimeException("그 사이 버전이 바뀌었습니다")

/** 검수한 뒤 내용이 바뀌었거나, 지금 유효한 승인이 없다. */
class ApprovalStaleException : RuntimeException("지금 내용에 유효한 승인이 아닙니다")

/** 로그에 남길 예외 종류. 메시지에는 행이나 본문의 값이 섞일 수 있어 적지 않는다. */
internal fun Throwable.kinds(): String = generateSequence(this) { it.cause }.joinToString(" <- ") { it.javaClass.simpleName }
