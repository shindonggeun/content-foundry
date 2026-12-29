package foundry.domainlayer.auth.adapter.`in`.web

import foundry.domainlayer.auth.application.service.AuthService
import foundry.global.web.ApiErrorWriter
import foundry.global.web.ErrorCode
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpMethod
import org.springframework.security.authentication.AuthenticationManager
import org.springframework.security.authentication.ProviderNotFoundException
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher.pathPattern
import org.springframework.security.web.util.matcher.OrRequestMatcher

/** health 와 로그인을 뺀 모든 경로는 세션이 필요하다. 2단계 인증을 마치지 않은 세션은 그중 일부만 쓴다. */
@Configuration(proxyBeanMethods = false)
@EnableWebSecurity
@Profile("api")
class SecurityConfig {
    /** 오류 디스패치(/error)도 이 체인을 지나므로 인증 없는 요청에는 401 본문만 나간다. */
    @Bean
    fun securityFilterChain(http: HttpSecurity, auth: AuthService, errors: ApiErrorWriter): SecurityFilterChain {
        val publicEndpoints = OrRequestMatcher(
            pathPattern(HttpMethod.GET, "/actuator/health"),
            pathPattern(HttpMethod.POST, "/api/v1/auth/login"),
        )
        // 해제와 복구 코드 재발급은 넣지 않는다. 확인을 마친 세션만 할 수 있다
        val pendingEndpoints = OrRequestMatcher(
            pathPattern(HttpMethod.GET, "/api/v1/auth/session"),
            pathPattern(HttpMethod.POST, "/api/v1/auth/logout"),
            pathPattern(HttpMethod.POST, "/api/v1/auth/mfa/verify"),
            pathPattern(HttpMethod.POST, "/api/v1/auth/mfa/totp"),
            pathPattern(HttpMethod.POST, "/api/v1/auth/mfa/totp/confirm"),
        )
        return http
            .authorizeHttpRequests {
                it.requestMatchers(publicEndpoints).permitAll()
                it.anyRequest().authenticated()
            }
            // 빈으로 등록하면 서블릿 필터로도 한 번 더 등록되므로 여기서 만든다
            .addFilterBefore(
                SessionAuthenticationFilter(auth, errors, publicEndpoints, pendingEndpoints),
                AnonymousAuthenticationFilter::class.java,
            )
            // HttpSession 을 만들지 않는다. 로그인은 user_sessions 에 저장한다
            .sessionManagement { it.sessionCreationPolicy(SessionCreationPolicy.STATELESS) }
            // CSRF 는 SessionAuthenticationFilter 가 세션과 함께 검사한다. CsrfFilter 는 인증보다 먼저 돌아
            // 세션 없는 요청이 401 이 아니라 403 이 되고 토큰 쿠키도 따로 만든다
            .csrf { it.disable() }
            .formLogin { it.disable() }
            .httpBasic { it.disable() }
            .logout { it.disable() }
            .requestCache { it.disable() }
            .exceptionHandling {
                it.authenticationEntryPoint { request, response, _ ->
                    errors.write(request, response, ErrorCode.AUTHENTICATION_REQUIRED)
                }
            }
            .build()
    }

    /** 항상 거절한다. 이 빈이 없으면 Boot 가 임시 비밀번호 사용자를 만들고 로그에 남긴다. */
    @Bean
    fun authenticationManager() = AuthenticationManager {
        throw ProviderNotFoundException("인증 수단이 없습니다")
    }
}
