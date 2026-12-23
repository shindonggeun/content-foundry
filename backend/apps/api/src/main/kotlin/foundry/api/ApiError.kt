package foundry.api

import org.springframework.http.HttpStatus

/** 모든 오류 응답의 본문. `contracts/openapi.yaml` 의 `Error` 와 같아야 한다. */
data class ApiError(
    val code: ErrorCode,
    val message: String,
    val traceId: String,
    val details: List<ErrorDetail> = emptyList(),
)

data class ErrorDetail(val path: String, val reason: String)

enum class ErrorCode(val status: HttpStatus) {
    AUTHENTICATION_REQUIRED(HttpStatus.UNAUTHORIZED),

    /** 멤버지만 이 행동의 권한이 없거나, 관리자가 아닌데 채널을 만들려 한다. 멤버가 아니면 [RESOURCE_NOT_FOUND] 다(ADR-020). */
    CHANNEL_ACCESS_DENIED(HttpStatus.FORBIDDEN),
    RESOURCE_NOT_FOUND(HttpStatus.NOT_FOUND),
    VALIDATION_FAILED(HttpStatus.BAD_REQUEST),
    UNPROCESSABLE_REQUEST(HttpStatus.UNPROCESSABLE_CONTENT),
    VERSION_CONFLICT(HttpStatus.CONFLICT),
    APPROVAL_STALE(HttpStatus.CONFLICT),
    IDEMPOTENCY_CONFLICT(HttpStatus.CONFLICT),
    JOB_STATE_CONFLICT(HttpStatus.CONFLICT),
    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR),
}
