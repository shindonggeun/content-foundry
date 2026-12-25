package foundry.api

import foundry.application.ActionNotAllowedException
import foundry.application.IdempotencyConflictException
import foundry.application.ResourceNotFoundException
import foundry.application.UnprocessableRequestException
import foundry.application.auth.LoginFailedException
import jakarta.servlet.RequestDispatcher
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.apache.tomcat.util.http.InvalidParameterException
import org.slf4j.LoggerFactory
import org.springframework.boot.webmvc.error.ErrorController
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.stereotype.Controller
import org.springframework.web.ErrorResponse
import org.springframework.web.HttpRequestMethodNotSupportedException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.servlet.NoHandlerFoundException
import tools.jackson.databind.json.JsonMapper

/** 오류 본문을 쓰는 유일한 곳. 필터, 컨트롤러, 오류 디스패치가 함께 쓴다. */
@Component
@Profile("api")
class ApiErrorWriter(private val json: JsonMapper) {
    fun write(
        request: HttpServletRequest,
        response: HttpServletResponse,
        code: ErrorCode,
        details: List<ErrorDetail> = emptyList(),
        message: String = code.message,
    ) {
        response.status = code.status.value()
        if (code == ErrorCode.AUTHENTICATION_REQUIRED) response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Session")
        response.contentType = MediaType.APPLICATION_JSON_VALUE
        json.writeValue(response.outputStream, ApiError(code, message, request.traceId, details))
    }
}

/** 예외를 오류 코드로 바꾼다. 모르는 예외는 로그에만 남기고 원인을 본문에 적지 않는다. */
@RestControllerAdvice
@Profile("api")
class ApiExceptionHandler(private val errors: ApiErrorWriter) {
    private val log = LoggerFactory.getLogger(javaClass)

    @ExceptionHandler
    fun handle(e: Exception, request: HttpServletRequest, response: HttpServletResponse) {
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
            is ActionNotAllowedException -> errors.write(request, response, ErrorCode.CHANNEL_ACCESS_DENIED)
            // 없는 경로와 지원하지 않는 메서드도 없는 자원과 같은 본문이다
            is ResourceNotFoundException, is NoHandlerFoundException, is HttpRequestMethodNotSupportedException ->
                errors.write(request, response, ErrorCode.RESOURCE_NOT_FOUND)
            is IdempotencyConflictException -> errors.write(request, response, ErrorCode.IDEMPOTENCY_CONFLICT)
            is UnprocessableRequestException ->
                errors.write(
                    request, response, ErrorCode.UNPROCESSABLE_REQUEST,
                    e.reasons.map { (name, reason) -> ErrorDetail("/$name", reason) },
                )
            else -> if (e is ErrorResponse && e.statusCode.is4xxClientError) {
                // 받지 않는 Content-Type, Accept 등 Spring 이 거절한 요청
                errors.write(request, response, ErrorCode.VALIDATION_FAILED)
            } else {
                log.error("요청을 처리하지 못했습니다", e)
                errors.write(request, response, ErrorCode.INTERNAL_ERROR)
            }
        }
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
