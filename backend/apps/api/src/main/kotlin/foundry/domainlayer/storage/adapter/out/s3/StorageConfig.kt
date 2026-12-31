package foundry.domainlayer.storage.adapter.out.s3

import foundry.domainlayer.storage.adapter.out.metrics.MeteredObjectStorage
import foundry.domainlayer.storage.application.port.out.ObjectStorage
import foundry.global.metrics.ExternalCallMetrics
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
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient
import software.amazon.awssdk.profiles.ProfileFile
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.retries.DefaultRetryStrategy
import software.amazon.awssdk.services.s3.S3Client
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URI

/** 키가 로그에 찍히지 않게 data class 로 두지 않는다. */
@ConfigurationProperties("foundry.storage")
class StorageProperties(
    val endpoint: String,
    val region: String,
    val bucket: String,
    val accessKey: String,
    val secretKey: String,
) {
    /** 넷은 함께 있거나 함께 비어 있어야 한다. */
    val missing: List<String>
        get() = mapOf(
            "STORAGE_ENDPOINT" to endpoint,
            "STORAGE_BUCKET" to bucket,
            "STORAGE_ACCESS_KEY" to accessKey,
            "STORAGE_SECRET_KEY" to secretKey,
        ).filterValues { it.isBlank() }.keys.toList()

    val enabled: Boolean get() = missing.isEmpty()
}

/** API 는 올린 파일을, worker 는 만든 파일을 다룬다. */
@Configuration(proxyBeanMethods = false)
@Profile("api | worker")
@EnableConfigurationProperties(StorageProperties::class)
class StorageConfig {
    @Bean
    fun objectStorage(properties: StorageProperties, calls: ExternalCallMetrics): ObjectStorage =
        if (properties.enabled) {
            MeteredObjectStorage(S3ObjectStorage(s3Client(properties), properties.bucket), calls)
        } else {
            DisabledObjectStorage
        }
}

/**
 * 적어 준 접속 정보만 쓴다. AWS 환경변수의 자격, `~/.aws`, 인스턴스 메타데이터, 환경변수와 JVM 속성의 HTTP 프록시는 찾지 않는다.
 *
 * 재시도하지 않는다. 받은 본문은 다시 보낼 수 없고, 다시 하는 일은 요청 멱등과 다음 정리 주기가 맡는다.
 */
internal fun s3Client(properties: StorageProperties): S3Client = S3Client.builder()
    .endpointOverride(URI.create(properties.endpoint))
    .region(Region.of(properties.region))
    .forcePathStyle(true)
    .credentialsProvider(
        StaticCredentialsProvider.create(AwsBasicCredentials.create(properties.accessKey, properties.secretKey)),
    )
    .httpClient(
        AbortingHttpClient(UrlConnectionHttpClient.create(::openDirectly)),
    )
    .overrideConfiguration {
        it.retryStrategy(DefaultRetryStrategy.doNotRetry()).defaultProfileFile(ProfileFile.aggregator().build())
    }
    .build()

/** 빌더의 프록시 설정으로는 JDK 가 `http.proxyHost` 를 다시 읽는 것을 막지 못해 연결을 직접 연다. */
private fun openDirectly(uri: URI): HttpURLConnection =
    (uri.toURL().openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
        connectTimeout = 3_000
        readTimeout = 30_000
    }

/** 일부만 적은 설정이면 DB 에 연결하기 전에 기동을 멈춘다. 메시지에 값을 적지 않는다. */
@Component
@Profile("api | worker")
class StorageSettingsGuard : BeanFactoryPostProcessor, EnvironmentAware {
    private lateinit var environment: Environment

    override fun setEnvironment(environment: Environment) {
        this.environment = environment
    }

    override fun postProcessBeanFactory(beanFactory: ConfigurableListableBeanFactory) {
        val missing = Binder.get(environment).bind("foundry.storage", StorageProperties::class.java).get().missing
        check(missing.size in setOf(0, 4)) { "STORAGE_* 네 개는 모두 적거나 모두 비웁니다. 빠진 이름: $missing" }
    }
}
