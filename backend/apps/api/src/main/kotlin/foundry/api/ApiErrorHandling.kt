package foundry.api

import foundry.application.ActionNotAllowedException
import foundry.application.ApprovalStaleException
import foundry.application.IdempotencyConflictException
import foundry.application.ResourceNotFoundException
import foundry.application.UnprocessableRequestException
import foundry.application.VersionConflictException
import foundry.application.asset.AssetStateConflictException
import foundry.application.asset.TransferLimitExceededException
import foundry.application.asset.UploadInterruptedException
import foundry.application.auth.LoginFailedException
import foundry.application.auth.MfaStateConflictException
import foundry.application.auth.RecentMfaRequiredException
import foundry.application.auth.SessionEndedException
import foundry.application.auth.TooManyAttemptsException
import foundry.application.budget.ReceiptMismatchException
import foundry.application.content.ContentStateConflictException
import foundry.application.conversation.AnswerInProgressException
import foundry.application.conversation.ProviderPausedException
import foundry.application.discovery.CandidateStateConflictException
import foundry.application.job.JobStateConflictException
import foundry.application.storage.StorageUnavailableException
import jakarta.servlet.RequestDispatcher
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.apache.tomcat.util.http.InvalidParameterException
import org.slf4j.LoggerFactory
import org.springframework.boot.webmvc.error.ErrorController
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.stereotype.Controller
import org.springframework.web.ErrorResponse
import org.springframework.web.HttpRequestMethodNotSupportedException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.servlet.HandlerMapping
import org.springframework.web.servlet.NoHandlerFoundException
import tools.jackson.core.exc.JacksonIOException
import tools.jackson.databind.json.JsonMapper
import java.io.IOException
import java.time.Duration

/** 오류 본문을 쓰는 유일한 곳. 필터, 컨트롤러, 오류 디스패치가 함께 쓴다. */
@Component
@Profile("api")
class ApiErrorWriter(private val json: JsonMapper) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** 이미 보내기 시작한 응답에는 쓰지 않는다. 파일 내용 뒤에 JSON 이 붙는다. */
    fun write(
        request: HttpServletRequest,
        response: HttpServletResponse,
        code: ErrorCode,
        details: List<ErrorDetail> = emptyList(),
        message: String = code.message,
        retryAfter: Duration? = null,
    ) {
        if (response.isCommitted) return
        response.status = code.status.value()
        if (code.status == HttpStatus.UNAUTHORIZED) response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Session")
        // 초 단위로 올린다. 0 이면 바로 다시 보내도 막힐 수 있다
        retryAfter?.let {
            response.setHeader(HttpHeaders.RETRY_AFTER, it.plusNanos(999_999_999).toSeconds().coerceAtLeast(1).toString())
        }
        response.contentType = MediaType.APPLICATION_JSON_VALUE
        try {
            json.writeValue(response.outputStream, ApiError(code, message, request.traceId, details))
        } catch (e: JacksonIOException) {
            log.debug("오류 응답을 받을 클라이언트가 끊겼습니다", e)
        }
    }
}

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
            is JobStateConflictException -> errors.write(request, response, ErrorCode.JOB_STATE_CONFLICT)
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

/** 컨트롤러에 닿기 전에 거절된 요청(방화벽 등). Boot 의 기본 오류 본문을 대신한다. */
@Controller
@Profile("api")
class ApiErrorController(private val errors: ApiErrorWriter) : ErrorController {
    @RequestMapping("/error")
    fun handle(request: HttpServletRequest, response: HttpServletResponse) {
        val code = when (request.getAttribute(RequestDispatcher.ERROR_STATUS_CODE) as Int?) {
            // null 은 /error 를 직접 부른 요청이다
            null, 404, 405 -> ErrorCode.RESOURCE_NOT_FOUND
            in 400..499 -> ErrorCode.VALIDATION_FAILED
            else -> ErrorCode.INTERNAL_ERROR
        }
        errors.write(request, response, code)
    }
}
