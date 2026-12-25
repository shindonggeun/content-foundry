package foundry.api.auth

import foundry.application.auth.AuthService
import foundry.application.auth.PasswordHasher
import foundry.application.auth.SessionStore
import foundry.application.auth.UserStore
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.config.BeanFactoryPostProcessor
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory
import org.springframework.boot.ApplicationRunner
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.context.EnvironmentAware
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import org.springframework.core.env.Environment
import org.springframework.stereotype.Component
import java.time.Duration

@ConfigurationProperties("foundry.auth")
class AuthProperties(val cookieSecure: Boolean, val sessionTtl: Duration, val bootstrapAdmin: BootstrapAdmin) {
    /** 로컬에서 쓸 첫 관리자. 둘 다 비어 있으면 만들지 않는다. */
    class BootstrapAdmin(val loginId: String, val password: String) {
        val given: Boolean get() = loginId.isNotEmpty() || password.isNotEmpty()
    }
}

@Configuration(proxyBeanMethods = false)
@Profile("api")
@EnableConfigurationProperties(AuthProperties::class)
class AuthConfig {
    @Bean
    fun authService(
        users: UserStore,
        sessions: SessionStore,
        passwords: PasswordHasher,
        properties: AuthProperties,
    ) = AuthService(users, sessions, passwords, properties.sessionTtl)

    /** migration 이 끝난 뒤 실행된다. 어느 환경에서 되는지는 [AuthSettingsGuard] 가 먼저 막는다. */
    @Bean
    fun bootstrapAdmin(auth: AuthService, properties: AuthProperties) = ApplicationRunner {
        val admin = properties.bootstrapAdmin
        if (admin.given && auth.registerAdmin(admin.loginId, admin.password)) {
            LoggerFactory.getLogger(AuthConfig::class.java).info("로컬 관리자를 만들었습니다")
        }
    }
}

/** 위험한 인증 설정이면 DB 에 연결하기 전에 기동을 멈춘다. 메시지에 값을 적지 않는다. */
@Component
@Profile("api")
class AuthSettingsGuard : BeanFactoryPostProcessor, EnvironmentAware {
    private lateinit var environment: Environment

    override fun setEnvironment(environment: Environment) {
        this.environment = environment
    }

    override fun postProcessBeanFactory(beanFactory: ConfigurableListableBeanFactory) {
        val profiles = environment.activeProfiles.toSet()
        val settings = Binder.get(environment).bind("foundry.auth", AuthProperties::class.java).get()
        val local = "prod" !in profiles && ("dev" in profiles || "test" in profiles)
        check(settings.cookieSecure || local) { "AUTH_COOKIE_SECURE=false 는 dev 나 test 프로필에서만 쓸 수 있습니다" }
        val admin = settings.bootstrapAdmin
        if (!admin.given) return
        check(local) { "BOOTSTRAP_ADMIN_* 은 dev 나 test 프로필에서만 쓸 수 있습니다" }
        check(LOGIN_ID.problem(admin.loginId) == null) { "BOOTSTRAP_ADMIN_LOGIN_ID 의 형식이 올바르지 않습니다" }
        check(admin.password.length >= 12 && fitsPasswordLimit(admin.password)) {
            "BOOTSTRAP_ADMIN_PASSWORD 는 12자 이상, ${MAX_PASSWORD_BYTES}바이트 이하여야 합니다"
        }
    }
}
