package foundry.domainlayer.auth.adapter.`in`.web

import foundry.domainlayer.auth.application.service.AuthService
import foundry.domainlayer.auth.domain.model.Session
import foundry.global.web.ApiErrorWriter
import foundry.global.web.ErrorCode
import jakarta.servlet.DispatcherType
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.core.context.SecurityContextImpl
import org.springframework.security.web.util.matcher.RequestMatcher
import org.springframework.web.filter.OncePerRequestFilter
import java.security.MessageDigest

const val SESSION_COOKIE = "cf_session"
const val CSRF_HEADER = "X-CSRF-Token"

/**
 * 세션 쿠키로 인증하고, 변경 요청이면 CSRF 토큰도 확인한다. 세션이 없으면 그대로 넘겨 보안 체인이 401 로 답한다.
 *
 * [publicEndpoints] 에서는 쿠키를 보지 않는다. 남은 쿠키 때문에 로그인이 막히거나 health 가 DB 에 묶이지 않는다.
 * 2단계 인증을 마치지 않은 세션은 [pendingEndpoints] 만 쓸 수 있고, 나머지는 없는 경로까지 모두 401 이다.
 */
class SessionAuthenticationFilter(
    private val auth: AuthService,
    private val errors: ApiErrorWriter,
    private val publicEndpoints: RequestMatcher,
    private val pendingEndpoints: RequestMatcher,
) : OncePerRequestFilter() {
    override fun shouldNotFilter(request: HttpServletRequest) = publicEndpoints.matches(request)

    /** 거르면 로그인한 사용자의 400, 500 이 오류 디스패치에서 401 로 바뀐다. */
    override fun shouldNotFilterErrorDispatch() = false

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        val session = try {
            request.sessionToken()?.let(auth::findSession)
        } catch (e: RuntimeException) {
            logger.error("세션을 조회하지 못했습니다", e)
            return errors.write(request, response, ErrorCode.INTERNAL_ERROR)
        }
        if (session != null) {
            // 오류 디스패치는 처음 요청에서 이미 확인했다
            if (request.dispatcherType == DispatcherType.REQUEST) {
                if (session.mfa.pending && !pendingEndpoints.matches(request)) {
                    return errors.write(request, response, ErrorCode.MFA_REQUIRED)
                }
                if (!request.csrfAllowed(session)) return errors.write(request, response, ErrorCode.CSRF_TOKEN_INVALID)
            }
            SecurityContextHolder.setContext(
                SecurityContextImpl(UsernamePasswordAuthenticationToken.authenticated(session, null, emptyList())),
            )
        }
        chain.doFilter(request, response)
    }

    private fun HttpServletRequest.sessionToken(): String? =
        cookies?.firstOrNull { it.name == SESSION_COOKIE }?.value?.takeIf(TOKEN::matches)

    private fun HttpServletRequest.csrfAllowed(session: Session): Boolean = method in SAFE_METHODS ||
        MessageDigest.isEqual(session.csrfToken.toByteArray(), getHeader(CSRF_HEADER).orEmpty().toByteArray())

    private companion object {
        /** 32바이트를 base64url 로 적은 길이. 다른 모양이면 DB 를 조회하지 않는다. */
        val TOKEN = Regex("[A-Za-z0-9_-]{43}")
        val SAFE_METHODS = setOf("GET", "HEAD", "OPTIONS", "TRACE")
    }
}
