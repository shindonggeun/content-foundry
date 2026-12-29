package foundry.global.web

import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Profile
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter

/**
 * 허용한 Host 이름으로 온 요청만 받는다. 127.0.0.1 에만 열어도 다른 사이트가 자기 도메인을 127.0.0.1 로 바꿔
 * 브라우저로 부를 수 있기 때문이다(DNS rebinding, ADR-030). 포트는 보지 않는다.
 */
@Component
@Profile("api")
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
class HostFilter(
    private val errors: ApiErrorWriter,
    @Value("\${foundry.http.allowed-hosts}") allowedHosts: List<String>,
) : OncePerRequestFilter() {
    private val allowed = allowedHosts.map { it.trim().lowercase() }.toSet()

    init {
        // 포트나 * 가 든 항목은 어떤 요청과도 맞지 않는다. 뜬 뒤 모두 400 이 되기 전에 알린다
        check(allowed.isNotEmpty() && allowed.all(NAME::matches)) {
            "API_ALLOWED_HOSTS 에는 포트와 스킴을 뺀 Host 이름만 적습니다"
        }
    }

    /** Tomcat 이 먼저 거절한 요청(TRACE 등)은 오류 디스패치로만 온다. */
    override fun shouldNotFilterErrorDispatch() = false

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        if (request.serverName?.lowercase() in allowed) return chain.doFilter(request, response)
        errors.write(
            request, response, ErrorCode.VALIDATION_FAILED,
            listOf(ErrorDetail("Host", "허용하지 않은 Host 입니다")),
        )
    }

    private companion object {
        val NAME = Regex("[a-z0-9]([a-z0-9.-]*[a-z0-9])?")
    }
}
