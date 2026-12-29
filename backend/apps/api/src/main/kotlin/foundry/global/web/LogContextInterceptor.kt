package foundry.global.web

import foundry.global.logging.LogKeys
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.MDC
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Component
import org.springframework.web.servlet.AsyncHandlerInterceptor
import org.springframework.web.servlet.HandlerMapping
import org.springframework.web.servlet.config.annotation.InterceptorRegistry
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer

/** 경로의 작업과 콘텐츠 ID 를 그 요청의 로그에 붙인다. 형식이 틀린 값은 사용자가 적은 글자라 넣지 않는다. */
@Component
@Profile("api")
class LogContextInterceptor : AsyncHandlerInterceptor, WebMvcConfigurer {
    override fun addInterceptors(registry: InterceptorRegistry) {
        registry.addInterceptor(this)
    }

    override fun preHandle(request: HttpServletRequest, response: HttpServletResponse, handler: Any): Boolean {
        val variables = request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE) as? Map<*, *>
        KEYS.forEach { key -> (variables?.get(key) as? String)?.takeIf(UUID_TEXT::matches)?.let { MDC.put(key, it) } }
        return true
    }

    /** 예외를 응답으로 바꾸며 남긴 로그까지 끝난 뒤다. 스레드는 다음 요청이 다시 쓴다. */
    override fun afterCompletion(request: HttpServletRequest, response: HttpServletResponse, handler: Any, ex: Exception?) =
        KEYS.forEach(MDC::remove)

    /** 비동기 응답(SSE)이 시작되면 이 스레드에서는 [afterCompletion] 이 불리지 않는다. */
    override fun afterConcurrentHandlingStarted(request: HttpServletRequest, response: HttpServletResponse, handler: Any) =
        KEYS.forEach(MDC::remove)

    private companion object {
        val KEYS = listOf(LogKeys.JOB_ID, LogKeys.CONTENT_ID)
    }
}
