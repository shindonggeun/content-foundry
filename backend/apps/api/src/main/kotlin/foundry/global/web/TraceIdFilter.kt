package foundry.global.web

import foundry.global.logging.withLogContext
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.context.annotation.Profile
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter
import java.util.UUID

private const val TRACE_ID = "traceId"

/** [TraceIdFilter] 가 만든 값. 응답 본문과 감사 기록, 로그가 같은 값을 쓴다. */
val HttpServletRequest.traceId: String
    get() = getAttribute(TRACE_ID) as String

/** 요청마다 새 traceId 를 만든다. 요청이 보낸 값은 쓰지 않는다. 보안 필터보다 먼저 돈다. */
@Component
@Profile("api")
@Order(Ordered.HIGHEST_PRECEDENCE)
class TraceIdFilter : OncePerRequestFilter() {
    /** 오류 디스패치도 처음 요청의 traceId 를 이어 쓴다. */
    override fun shouldNotFilterErrorDispatch() = false

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        if (request.getAttribute(TRACE_ID) == null) request.setAttribute(TRACE_ID, UUID.randomUUID().toString())
        withLogContext(request.traceId) { chain.doFilter(request, response) }
    }
}
