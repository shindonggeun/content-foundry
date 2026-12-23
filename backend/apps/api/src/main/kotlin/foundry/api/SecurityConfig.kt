package foundry.api

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.security.authentication.AuthenticationManager
import org.springframework.security.authentication.ProviderNotFoundException
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.web.AuthenticationEntryPoint
import org.springframework.security.web.SecurityFilterChain
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

/** health 를 뺀 모든 경로는 인증이 필요하다. P0 에는 인증 수단이 없으므로 모두 401 이다. */
@Configuration(proxyBeanMethods = false)
@EnableWebSecurity
@Profile("api")
class SecurityConfig {
    /** 오류 디스패치(/error)도 이 체인을 지나므로 인증 없는 요청에는 401 본문만 나간다. */
    @Bean
    fun securityFilterChain(http: HttpSecurity, json: JsonMapper): SecurityFilterChain = http
        .authorizeHttpRequests {
            it.requestMatchers(HttpMethod.GET, "/actuator/health").permitAll()
            it.anyRequest().authenticated()
        }
        .sessionManagement { it.sessionCreationPolicy(SessionCreationPolicy.STATELESS) }
        // 지금은 쿠키로 인증하지 않는다. #18 에서 세션 쿠키를 고르면 다시 켠다
        .csrf { it.disable() }
        .formLogin { it.disable() }
        .httpBasic { it.disable() }
        .logout { it.disable() }
        .requestCache { it.disable() }
        .exceptionHandling { it.authenticationEntryPoint(unauthorized(json)) }
        .build()

    /** 항상 거절한다. 이 빈이 없으면 Boot 가 임시 비밀번호 사용자를 만들고 로그에 남긴다. */
    @Bean
    fun authenticationManager() = AuthenticationManager {
        throw ProviderNotFoundException("인증 수단이 없습니다")
    }

    private fun unauthorized(json: JsonMapper) = AuthenticationEntryPoint { _, response, _ ->
        val code = ErrorCode.AUTHENTICATION_REQUIRED
        response.status = code.status.value()
        response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer")
        response.contentType = MediaType.APPLICATION_JSON_VALUE
        json.writeValue(response.outputStream, ApiError(code, "인증이 필요합니다", UUID.randomUUID().toString()))
    }
}
