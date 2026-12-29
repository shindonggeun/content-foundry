package foundry.global.web

import jakarta.servlet.RequestDispatcher
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.boot.webmvc.error.ErrorController
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.stereotype.Controller
import org.springframework.web.bind.annotation.RequestMapping
import tools.jackson.core.exc.JacksonIOException
import tools.jackson.databind.json.JsonMapper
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
