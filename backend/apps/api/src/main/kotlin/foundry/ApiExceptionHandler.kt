package foundry

import foundry.domainlayer.asset.application.service.AssetInUseException
import foundry.domainlayer.asset.application.service.TransferLimitExceededException
import foundry.domainlayer.asset.domain.model.AssetStateConflictException
import foundry.domainlayer.asset.domain.model.UploadInterruptedException
import foundry.domainlayer.auth.application.service.LoginFailedException
import foundry.domainlayer.auth.application.service.MfaStateConflictException
import foundry.domainlayer.auth.application.service.RecentMfaRequiredException
import foundry.domainlayer.auth.application.service.SessionEndedException
import foundry.domainlayer.auth.application.service.TooManyAttemptsException
import foundry.domainlayer.budget.application.service.ReceiptMismatchException
import foundry.domainlayer.content.domain.model.ContentStateConflictException
import foundry.domainlayer.conversation.domain.model.AnswerInProgressException
import foundry.domainlayer.conversation.domain.model.ProviderPausedException
import foundry.domainlayer.discovery.domain.model.CandidateStateConflictException
import foundry.domainlayer.job.application.service.JobStateConflictException
import foundry.domainlayer.storage.domain.model.StorageUnavailableException
import foundry.global.error.ActionNotAllowedException
import foundry.global.error.ApprovalStaleException
import foundry.global.error.IdempotencyConflictException
import foundry.global.error.ResourceNotFoundException
import foundry.global.error.UnprocessableRequestException
import foundry.global.error.VersionConflictException
import foundry.global.web.ApiErrorWriter
import foundry.global.web.ErrorCode
import foundry.global.web.ErrorDetail
import foundry.global.web.InvalidRequestException
import foundry.global.web.RangeNotSatisfiableException
import jakarta.servlet.RequestDispatcher
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.apache.tomcat.util.http.InvalidParameterException
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpHeaders
import org.springframework.web.ErrorResponse
import org.springframework.web.HttpRequestMethodNotSupportedException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.servlet.HandlerMapping
import org.springframework.web.servlet.NoHandlerFoundException
import java.io.IOException

private const val RETRY_AFTER_SECONDS = "5"

/** 예외를 오류 코드로 바꾼다. 모르는 예외는 로그에만 남기고 원인을 본문에 적지 않는다. */
@RestControllerAdvice
@Profile("api")
class ApiExceptionHandler(private val errors: ApiErrorWriter) {
    private val log = LoggerFactory.getLogger(javaClass)

    /**
     * 보내던 응답이 실패하면 받은 예외를 그대로 던진다. 여기서 삼키면 정상 종료로 보여, 약속한 길이보다 짧은 응답이
     * 열린 연결에 남는다. 던지면 Tomcat 이 연결을 끊어 잘린 것을 알린다.
     */
    @ExceptionHandler
    fun handle(e: Exception, request: HttpServletRequest, response: HttpServletResponse) {
        if (response.isCommitted) {
            if (request.getAttribute(RequestDispatcher.ERROR_EXCEPTION) !is IOException) throw e
            // 요청 본문이 끊기거나 멈추면 Tomcat 이 먼저 400 이나 408 로 정하고 응답을 닫아 둔다. 던지면 500 이 되므로 /error 에
            // 맡긴다. 응답을 받던 클라이언트가 끊겨도 여기로 온다
            when (e) {
                is InvalidRequestException, is UploadInterruptedException, is IOException ->
                    log.debug("연결이 끊겨 요청을 끝내지 못했습니다", e)
                else -> log.error("연결이 끊긴 요청에서 처리하지 못한 오류가 났습니다", e)
            }
            return
        }
        when (e) {
            is InvalidRequestException ->
                errors.write(request, response, ErrorCode.VALIDATION_FAILED, e.details)
            // 쿼리를 디코딩할 수 없다(%zz 등). Tomcat 이 매개변수를 처음 읽을 때 던진다
            is InvalidParameterException -> errors.write(request, response, ErrorCode.VALIDATION_FAILED)
            is LoginFailedException -> {
                // 로그인 ID 자리에 비밀번호를 적는 실수가 있어 입력값은 남기지 않는다
                log.warn("로그인에 실패했습니다")
                errors.write(
                    request, response, ErrorCode.AUTHENTICATION_REQUIRED,
                    message = "로그인 ID 또는 비밀번호가 올바르지 않습니다",
                )
            }
            is TooManyAttemptsException -> {
                log.warn("시도가 많아 막았습니다. 범위 {}", e.scope)
                errors.write(request, response, ErrorCode.TOO_MANY_ATTEMPTS, retryAfter = e.retryAfter)
            }
            is SessionEndedException -> errors.write(request, response, ErrorCode.AUTHENTICATION_REQUIRED)
            is RecentMfaRequiredException -> errors.write(request, response, ErrorCode.RECENT_MFA_REQUIRED)
            is MfaStateConflictException -> errors.write(request, response, ErrorCode.MFA_STATE_CONFLICT)
            is ActionNotAllowedException -> errors.write(request, response, ErrorCode.CHANNEL_ACCESS_DENIED)
            // 없는 경로와 지원하지 않는 메서드도 없는 자원과 같은 본문이다
            is ResourceNotFoundException, is NoHandlerFoundException, is HttpRequestMethodNotSupportedException ->
                errors.write(request, response, ErrorCode.RESOURCE_NOT_FOUND)
            is VersionConflictException -> errors.write(request, response, ErrorCode.VERSION_CONFLICT)
            is ApprovalStaleException -> errors.write(request, response, ErrorCode.APPROVAL_STALE)
            is IdempotencyConflictException -> errors.write(request, response, ErrorCode.IDEMPOTENCY_CONFLICT)
            is UnprocessableRequestException -> {
                // 경로 매개변수는 이름 그대로, 본문 필드는 JSON Pointer 로 적는다
                val parameters = request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE) as? Map<*, *>
                errors.write(
                    request, response, ErrorCode.UNPROCESSABLE_REQUEST,
                    e.reasons.map { (name, reason) ->
                        ErrorDetail(if (parameters?.containsKey(name) == true) name else "/$name", reason)
                    },
                )
            }
            is ReceiptMismatchException -> errors.write(
                request, response, ErrorCode.UNPROCESSABLE_REQUEST,
                e.fields.map { ErrorDetail("/receipt/$it", "이 요청의 값과 맞지 않습니다") },
            )
            is JobStateConflictException ->
                errors.write(request, response, ErrorCode.JOB_STATE_CONFLICT, message = e.message)
            is AssetInUseException -> errors.write(
                request, response, ErrorCode.ASSET_STATE_CONFLICT,
                e.references.map { ErrorDetail("/references/${it.kind.name}", it.id.toString()) },
                message = e.message,
            )
            is AssetStateConflictException ->
                errors.write(request, response, ErrorCode.ASSET_STATE_CONFLICT, message = e.message)
            is CandidateStateConflictException ->
                errors.write(request, response, ErrorCode.TOPIC_CANDIDATE_STATE_CONFLICT, message = e.message)
            is ContentStateConflictException ->
                errors.write(request, response, ErrorCode.CONTENT_STATE_CONFLICT, message = e.message)
            is AnswerInProgressException ->
                errors.write(request, response, ErrorCode.ANSWER_IN_PROGRESS, message = e.message)
            is ProviderPausedException ->
                errors.write(request, response, ErrorCode.PROVIDER_LIMIT_REACHED, retryAfter = e.retryAfter)
            is UploadInterruptedException ->
                errors.write(
                    request, response, ErrorCode.VALIDATION_FAILED,
                    listOf(ErrorDetail(HttpHeaders.CONTENT_LENGTH, "본문이 이 길이만큼 제한 시간 안에 오지 않았습니다")),
                )
            is RangeNotSatisfiableException -> {
                response.setHeader(HttpHeaders.CONTENT_RANGE, "bytes */${e.size}")
                errors.write(request, response, ErrorCode.RANGE_NOT_SATISFIABLE)
            }
            is StorageUnavailableException -> {
                log.warn("저장소를 쓸 수 없습니다: {}", e.message, e.cause)
                writeStorageUnavailable(request, response)
            }
            is TransferLimitExceededException -> {
                log.warn(e.message)
                writeStorageUnavailable(request, response)
            }
            else -> if (e is ErrorResponse && e.statusCode.is4xxClientError) {
                // 받지 않는 Content-Type, Accept 등 Spring 이 거절한 요청
                errors.write(request, response, ErrorCode.VALIDATION_FAILED)
            } else {
                log.error("요청을 처리하지 못했습니다", e)
                errors.write(request, response, ErrorCode.INTERNAL_ERROR)
            }
        }
    }

    private fun writeStorageUnavailable(request: HttpServletRequest, response: HttpServletResponse) {
        response.setHeader(HttpHeaders.RETRY_AFTER, RETRY_AFTER_SECONDS)
        errors.write(request, response, ErrorCode.STORAGE_UNAVAILABLE)
    }
}
