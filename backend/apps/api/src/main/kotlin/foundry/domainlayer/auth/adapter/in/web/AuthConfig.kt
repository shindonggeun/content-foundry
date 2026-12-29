package foundry.domainlayer.auth.adapter.`in`.web

import foundry.domainlayer.auth.application.port.out.MfaStore
import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.application.port.out.SecretCipher
import foundry.domainlayer.auth.application.port.out.SessionStore
import foundry.domainlayer.auth.application.port.out.ThrottleStore
import foundry.domainlayer.auth.application.port.out.UserStore
import foundry.domainlayer.auth.application.service.AttemptThrottle
import foundry.domainlayer.auth.application.service.AuthService
import foundry.domainlayer.auth.application.service.MfaService
import foundry.domainlayer.auth.application.service.RecentMfa
import foundry.domainlayer.auth.domain.model.AuthSettings
import foundry.global.audit.AuditStore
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
import org.springframework.transaction.support.TransactionOperations
import java.time.Duration
import java.util.Base64

@ConfigurationProperties("foundry.auth")
class AuthProperties(
    val cookieSecure: Boolean,
    val sessionTtl: Duration,
    /** `X-Forwarded-For` 를 믿을 프록시의 CIDR. 비어 있으면 헤더를 보지 않는다. */
    val trustedProxies: List<String>,
    val mfa: Mfa,
    val bootstrapAdmin: BootstrapAdmin,
) {
    /** [encryptionKey] 는 32바이트의 base64 다. 비어 있으면 TOTP 를 등록할 수 없다. */
    class Mfa(val required: Boolean, val optionalInProd: Boolean, val encryptionKey: String, val issuer: String)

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
    fun authSettings(properties: AuthProperties) = AuthSettings(properties.sessionTtl, properties.mfa.required, properties.mfa.issuer)

    @Bean
    fun attemptThrottle(store: ThrottleStore) = AttemptThrottle(store)

    /** 비밀번호 비교는 트랜잭션 밖에서 해야 하므로 `@Transactional` 대신 [tx] 로 필요한 곳만 묶는다. */
    @Bean
    fun authService(
        users: UserStore,
        sessions: SessionStore,
        passwords: PasswordHasher,
        throttle: AttemptThrottle,
        audit: AuditStore,
        tx: TransactionOperations,
        settings: AuthSettings,
        recentMfa: RecentMfa,
    ) = AuthService(users, sessions, passwords, throttle, audit, tx, settings, recentMfa)

    @Bean
    fun mfaService(
        auth: AuthService,
        mfa: MfaStore,
        sessions: SessionStore,
        cipher: SecretCipher,
        throttle: AttemptThrottle,
        audit: AuditStore,
        tx: TransactionOperations,
        settings: AuthSettings,
    ) = MfaService(auth, mfa, sessions, cipher, throttle, audit, tx, settings)

    /** 형식은 [AuthSettingsGuard] 가 먼저 확인한다. */
    @Bean
    fun clientAddress(properties: AuthProperties) = ClientAddress(properties.trustedProxies.mapNotNull(Cidr::parse))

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
        if (admin.given) {
            check(local) { "BOOTSTRAP_ADMIN_* 은 dev 나 test 프로필에서만 쓸 수 있습니다" }
            check(LOGIN_ID.problem(admin.loginId) == null) { "BOOTSTRAP_ADMIN_LOGIN_ID 의 형식이 올바르지 않습니다" }
            check(newPasswordProblem(admin.password) == null) {
                "BOOTSTRAP_ADMIN_PASSWORD 는 ${MIN_NEW_PASSWORD_LENGTH}자 이상, ${MAX_PASSWORD_BYTES}바이트 이하여야 합니다"
            }
        }
        val mfa = settings.mfa
        check(mfa.required || mfa.optionalInProd || "prod" !in profiles) {
            "prod 프로필은 AUTH_MFA_REQUIRED=true 가 필요합니다. 비밀번호만으로 열려면 AUTH_MFA_OPTIONAL_IN_PROD=true 도 적습니다"
        }
        check(mfa.encryptionKey.isEmpty() || isEncryptionKey(mfa.encryptionKey)) {
            "AUTH_MFA_ENCRYPTION_KEY 는 32바이트를 base64 로 적은 값이어야 합니다"
        }
        check(!mfa.required || mfa.encryptionKey.isNotEmpty()) {
            "AUTH_MFA_REQUIRED=true 면 AUTH_MFA_ENCRYPTION_KEY 가 필요합니다"
        }
        check(settings.trustedProxies.all { Cidr.parse(it) != null }) {
            "AUTH_TRUSTED_PROXIES 는 10.0.0.0/8 같은 CIDR 의 쉼표 목록이어야 하고 /0 은 쓸 수 없습니다"
        }
        val log = LoggerFactory.getLogger(javaClass)
        if (!mfa.required && !local) log.warn("2단계 인증이 필수가 아닙니다. 로그인 정보가 새면 바로 뚫립니다. AUTH_MFA_REQUIRED=true 를 권합니다")
        if (settings.trustedProxies.isEmpty() && "prod" in profiles) {
            log.warn("AUTH_TRUSTED_PROXIES 가 비어 있습니다. 프록시 뒤라면 모든 사용자의 로그인 시도를 한 주소로 셉니다")
        }
    }

    private fun isEncryptionKey(text: String) = try {
        Base64.getDecoder().decode(text).size == 32
    } catch (_: IllegalArgumentException) {
        false
    }
}
