package foundry.global.web

import org.springframework.http.HttpStatus

/** 모든 오류 응답의 본문. `contracts/openapi.yaml` 의 `Error` 와 같아야 한다. */
data class ApiError(
    val code: ErrorCode,
    val message: String,
    val traceId: String,
    val details: List<ErrorDetail> = emptyList(),
)

data class ErrorDetail(val path: String, val reason: String)

enum class ErrorCode(val status: HttpStatus, val message: String) {
    AUTHENTICATION_REQUIRED(HttpStatus.UNAUTHORIZED, "인증이 필요합니다"),

    /** 세션은 유효하지만 2단계 인증을 마치지 않았다. */
    MFA_REQUIRED(HttpStatus.UNAUTHORIZED, "2단계 인증이 필요합니다"),

    /** 세션은 유효하지만 변경 요청에 그 세션의 CSRF 토큰이 없다. */
    CSRF_TOKEN_INVALID(HttpStatus.FORBIDDEN, "X-CSRF-Token 이 없거나 올바르지 않습니다"),

    /** 되돌리기 어려운 작업인데 최근에 2단계 인증을 확인하지 않았다. */
    RECENT_MFA_REQUIRED(HttpStatus.FORBIDDEN, "최근 2단계 인증이 필요합니다"),

    /** 멤버지만 이 행동의 권한이 없거나, 관리자만 하는 일을 관리자가 아닌 사람이 요청한다. 멤버가 아니면 [RESOURCE_NOT_FOUND] 다(ADR-020). */
    CHANNEL_ACCESS_DENIED(HttpStatus.FORBIDDEN, "이 행동의 권한이 없습니다"),
    RESOURCE_NOT_FOUND(HttpStatus.NOT_FOUND, "자원을 찾을 수 없습니다"),
    VALIDATION_FAILED(HttpStatus.BAD_REQUEST, "요청 형식이 올바르지 않습니다"),
    UNPROCESSABLE_REQUEST(HttpStatus.UNPROCESSABLE_CONTENT, "처리할 수 없는 입력입니다"),
    VERSION_CONFLICT(HttpStatus.CONFLICT, "그 사이 버전이 바뀌었습니다"),
    APPROVAL_STALE(HttpStatus.CONFLICT, "검수한 내용이 그 사이 바뀌었습니다"),
    IDEMPOTENCY_CONFLICT(HttpStatus.CONFLICT, "같은 Idempotency-Key 를 다른 요청에 썼습니다"),
    JOB_STATE_CONFLICT(HttpStatus.CONFLICT, "지금 작업 상태에서는 할 수 없습니다"),
    ASSET_STATE_CONFLICT(HttpStatus.CONFLICT, "지금 파일 상태에서는 할 수 없습니다"),
    TOPIC_CANDIDATE_STATE_CONFLICT(HttpStatus.CONFLICT, "지금 소재 상태에서는 할 수 없습니다"),

    /** 콘텐츠의 상태가 맞지 않거나, 서버가 받는 큰 요청이 한도에 닿았다. 문구로 구분한다. */
    CONTENT_STATE_CONFLICT(HttpStatus.CONFLICT, "지금 콘텐츠 상태에서는 할 수 없습니다"),

    /** 앞 답변이 끝나지 않았거나, 서버가 동시에 만드는 답변이 한도에 닿았다. 문구로 구분한다. */
    ANSWER_IN_PROGRESS(HttpStatus.CONFLICT, "앞 답변이 아직 끝나지 않았습니다"),
    RANGE_NOT_SATISFIABLE(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE, "요청한 구간이 파일 크기를 벗어났습니다"),
    MFA_STATE_CONFLICT(HttpStatus.CONFLICT, "지금 2단계 인증 상태에서는 할 수 없습니다"),
    TOO_MANY_ATTEMPTS(HttpStatus.TOO_MANY_REQUESTS, "시도가 많아 잠시 막혔습니다"),

    /** 글 공급사가 사용 한도에 닿아 새 요청을 멈췄다. 저장한 것은 없다. */
    PROVIDER_LIMIT_REACHED(HttpStatus.TOO_MANY_REQUESTS, "공급사의 사용 한도에 닿아 잠시 멈췄습니다"),
    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "서버 오류가 발생했습니다"),

    /** 저장소가 없거나 답하지 않거나 동시 전송 한도에 닿았다. */
    STORAGE_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "지금 파일을 처리할 수 없습니다. 잠시 뒤 다시 시도합니다"),
}
