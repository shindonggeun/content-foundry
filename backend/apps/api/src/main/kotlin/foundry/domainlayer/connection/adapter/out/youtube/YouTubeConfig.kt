package foundry.domainlayer.connection.adapter.out.youtube

import foundry.domainlayer.connection.adapter.out.security.AesGcmTokenCipher
import foundry.domainlayer.connection.application.port.out.GoogleAuth
import foundry.domainlayer.connection.application.port.out.TokenCipher
import org.springframework.beans.factory.config.BeanFactoryPostProcessor
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.context.EnvironmentAware
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import org.springframework.core.env.Environment
import org.springframework.stereotype.Component
import java.net.URI
import java.util.Base64

private const val CALLBACK_PATH = "/api/v1/oauth/google/callback"
private const val KEY_BYTES = 32

/** 비밀값이 로그에 찍히지 않게 data class 로 두지 않는다. */
@ConfigurationProperties("foundry.youtube")
class YouTubeProperties(
    val clientId: String,
    val clientSecret: String,
    /** Google 에 등록한 주소와 글자까지 같아야 한다. 고치지 않고 그대로 보낸다. */
    val redirectUri: String,
    /** 32바이트의 base64. */
    val tokenKey: String,
    /** 앞서 쓰던 [tokenKey]. 저장한 토큰을 읽는 데만 쓴다. */
    val previousTokenKeys: List<String>,
) {
    /** 넷은 함께 있거나 함께 비어 있어야 한다. */
    val missing: List<String>
        get() = mapOf(
            "YOUTUBE_OAUTH_CLIENT_ID" to clientId,
            "YOUTUBE_OAUTH_CLIENT_SECRET" to clientSecret,
            "YOUTUBE_OAUTH_REDIRECT_URI" to redirectUri,
            "YOUTUBE_TOKEN_ENCRYPTION_KEY" to tokenKey,
        ).filterValues { it.isBlank() }.keys.toList()

    val enabled: Boolean get() = missing.isEmpty()
}

/** 부르는 곳이 없는 worker 가 client secret 과 토큰 키를 읽지 않게 API 에만 둔다. */
@Configuration(proxyBeanMethods = false)
@Profile("api")
@EnableConfigurationProperties(YouTubeProperties::class)
class YouTubeConfig {
    @Bean
    fun googleEndpoints() = GoogleEndpoints.GOOGLE

    @Bean
    fun googleAuth(endpoints: GoogleEndpoints, properties: YouTubeProperties): GoogleAuth = GoogleOAuthClient(endpoints, properties)

    /** 형식은 [YouTubeSettingsGuard] 가 먼저 확인한다. */
    @Bean
    fun tokenCipher(properties: YouTubeProperties): TokenCipher = AesGcmTokenCipher(
        current = properties.tokenKey.takeIf { properties.enabled }?.let(::decodeKey),
        previous = properties.previousTokenKeys.mapNotNull(::decodeKey),
    )
}

/** 일부만 적었거나 틀린 설정이면 DB 에 연결하기 전에 기동을 멈춘다. 메시지에 값을 적지 않는다. */
@Component
@Profile("api")
class YouTubeSettingsGuard : BeanFactoryPostProcessor, EnvironmentAware {
    private lateinit var environment: Environment

    override fun setEnvironment(environment: Environment) {
        this.environment = environment
    }

    override fun postProcessBeanFactory(beanFactory: ConfigurableListableBeanFactory) {
        val settings = Binder.get(environment).bind("foundry.youtube", YouTubeProperties::class.java).get()
        val missing = settings.missing
        check(missing.size in setOf(0, 4)) {
            "YOUTUBE_OAUTH_* 세 개와 YOUTUBE_TOKEN_ENCRYPTION_KEY 는 모두 적거나 모두 비웁니다. 빠진 이름: $missing"
        }
        if (!settings.enabled) {
            check(settings.previousTokenKeys.isEmpty()) {
                "YOUTUBE_TOKEN_PREVIOUS_KEYS 는 YOUTUBE_TOKEN_ENCRYPTION_KEY 와 함께 적습니다"
            }
            return
        }
        check(isRedirectUri(settings.redirectUri)) {
            "YOUTUBE_OAUTH_REDIRECT_URI 는 https://<화면 호스트>$CALLBACK_PATH 여야 합니다. http 는 이 컴퓨터의 주소만 받습니다"
        }
        check(decodeKey(settings.tokenKey) != null) { "YOUTUBE_TOKEN_ENCRYPTION_KEY 는 ${KEY_BYTES}바이트를 base64 로 적은 값이어야 합니다" }
        check(settings.previousTokenKeys.all { decodeKey(it) != null }) {
            "YOUTUBE_TOKEN_PREVIOUS_KEYS 는 ${KEY_BYTES}바이트를 base64 로 적은 값의 쉼표 목록이어야 합니다"
        }
        // 키를 바꾸며 새 값을 적지 않은 것이다. 바꿨다고 믿고 앞의 키를 버리면 토큰을 잃는다
        check(settings.previousTokenKeys.none { decodeKey(it).contentEquals(decodeKey(settings.tokenKey)) }) {
            "YOUTUBE_TOKEN_PREVIOUS_KEYS 에 지금 키(YOUTUBE_TOKEN_ENCRYPTION_KEY)를 적을 수 없습니다"
        }
    }
}

private fun decodeKey(text: String): ByteArray? = try {
    Base64.getDecoder().decode(text).takeIf { it.size == KEY_BYTES }
} catch (_: IllegalArgumentException) {
    null
}

private fun isRedirectUri(text: String): Boolean {
    val uri = runCatching { URI(text) }.getOrNull() ?: return false
    val host = uri.host ?: return false
    val schemes = if (host in LOOPBACK) setOf("https", "http") else setOf("https")
    return uri.scheme in schemes && uri.rawPath == CALLBACK_PATH &&
        uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null
}

private val LOOPBACK = setOf("localhost", "127.0.0.1", "[::1]")
