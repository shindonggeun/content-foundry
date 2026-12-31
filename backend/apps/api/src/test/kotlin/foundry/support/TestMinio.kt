package foundry.support

import foundry.domainlayer.storage.adapter.out.s3.S3ObjectStorage
import foundry.domainlayer.storage.adapter.out.s3.StorageProperties
import foundry.domainlayer.storage.adapter.out.s3.s3Client
import foundry.domainlayer.storage.application.port.out.ObjectStorage
import foundry.domainlayer.storage.domain.model.ByteRange
import foundry.domainlayer.storage.domain.model.FinalKey
import foundry.domainlayer.storage.domain.model.ObjectKey
import foundry.domainlayer.storage.domain.model.TempKey
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.util.TestPropertyValues
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.ContextConfiguration
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.containers.wait.strategy.WaitAllStrategy
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.utility.DockerImageName
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.S3Object
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.time.Duration
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** [PostgresApiTest] 에 실제 MinIO 를 더한다. 저장소 빈은 [StorageProbe] 로 감싼다. */
@Target(AnnotationTarget.CLASS)
@Testcontainers
@EnabledWithDockerOrOnCi
@ActiveProfiles("api")
@ContextConfiguration(initializers = [PostgresSettings::class, MinioSettings::class])
@Import(StorageProbeConfig::class)
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "BOOTSTRAP_ADMIN_LOGIN_ID=", "BOOTSTRAP_ADMIN_PASSWORD=", "AUTH_COOKIE_SECURE=true",
        "PUSH_VAPID_PUBLIC_KEY=", "PUSH_VAPID_PRIVATE_KEY=", "PUSH_VAPID_SUBJECT=",
        "YOUTUBE_OAUTH_CLIENT_ID=", "YOUTUBE_OAUTH_CLIENT_SECRET=", "YOUTUBE_OAUTH_REDIRECT_URI=",
        "YOUTUBE_TOKEN_ENCRYPTION_KEY=", "YOUTUBE_TOKEN_PREVIOUS_KEYS=",
        "TEXT_PROVIDER=fake", "CHATGPT_MODEL=", "SEARCH_PROVIDER=fake", "SEARXNG_URL=",
    ],
)
annotation class StorageApiTest

class MinioSettings : ApplicationContextInitializer<ConfigurableApplicationContext> {
    override fun initialize(context: ConfigurableApplicationContext) {
        TestPropertyValues.of(TestMinio.settings).applyTo(context)
    }
}

/** 처음 쓸 때 시작한다. 버킷 하나를 나눠 쓰므로 테스트는 자기 채널과 asset 의 키만 본다. 접속 키는 실행마다 새로 만든다. */
object TestMinio {
    /** 공식 이미지를 더는 받을 수 없다(ADR-033). 태그는 2025.7.23-debian-12-r5 다. */
    private const val IMAGE =
        "bitnamilegacy/minio@sha256:6dabb4a2088c9a79908de3bc05f4586c23ad2182c8908e7e3acbf61c1467fb20"
    private const val BUCKET = "content-foundry-test"
    private const val PORT = 9000
    private val accessKey = "test-${UUID.randomUUID()}"
    private val secretKey = "${UUID.randomUUID()}"

    private val container by lazy {
        GenericContainer(DockerImageName.parse(IMAGE))
            .withEnv("MINIO_ROOT_USER", accessKey)
            .withEnv("MINIO_ROOT_PASSWORD", secretKey)
            .withEnv("MINIO_DEFAULT_BUCKETS", BUCKET)
            .withExposedPorts(PORT)
            // 이 이미지는 버킷을 만드는 동안 임시 서버를 같은 포트로 띄웠다 끈다. health 만 보면 그 서버를 기다린 것이 된다
            .waitingFor(
                WaitAllStrategy()
                    .withStrategy(Wait.forLogMessage(".*API: http.*\\n", 1))
                    .withStrategy(Wait.forHttp("/minio/health/ready").forPort(PORT)),
            )
            .apply { start() }
    }

    fun properties(accessKey: String = this.accessKey, secretKey: String = this.secretKey) = StorageProperties(
        "http://${container.host}:${container.getMappedPort(PORT)}", "us-east-1", BUCKET, accessKey, secretKey,
    )

    /** 앱에 넘기는 접속 정보. */
    val settings: List<String>
        get() = properties().let {
            listOf(
                "STORAGE_ENDPOINT=${it.endpoint}",
                "STORAGE_REGION=${it.region}",
                "STORAGE_BUCKET=${it.bucket}",
                "STORAGE_ACCESS_KEY=${it.accessKey}",
                "STORAGE_SECRET_KEY=${it.secretKey}",
            )
        }

    /** 앱을 거치지 않고 버킷을 들여다본다. */
    private val s3: S3Client by lazy { s3Client(properties()) }

    fun storage(properties: StorageProperties = properties()) = S3ObjectStorage(s3Client(properties), properties.bucket)

    fun objects(prefix: String): List<S3Object> = s3.listObjectsV2 { it.bucket(BUCKET).prefix(prefix) }.contents()

    fun uploads(channel: UUID, asset: UUID): List<S3Object> = objects(TempKey.prefix(channel, asset))

    fun url(key: String): String = "${properties().endpoint}/$BUCKET/$key"
}

@TestConfiguration(proxyBeanMethods = false)
class StorageProbeConfig {
    companion object {
        @Bean
        @JvmStatic
        fun storageProbeInstaller() = object : BeanPostProcessor {
            override fun postProcessAfterInitialization(bean: Any, beanName: String): Any =
                if (bean is ObjectStorage) StorageProbe(bean) else bean
        }
    }
}

/** 저장소 호출을 세고, [during] 동안 다른 구현으로 바꿔 실패와 지연을 만든다. */
class StorageProbe(val real: ObjectStorage) : ObjectStorage {
    val calls = AtomicInteger()

    @Volatile
    private var target = real

    fun <T> during(other: ObjectStorage, block: () -> T): T {
        target = other
        try {
            return block()
        } finally {
            target = real
        }
    }

    private fun next(): ObjectStorage = target.also { calls.incrementAndGet() }

    override val enabled get() = real.enabled

    override fun put(key: TempKey, body: InputStream, length: Long, timeout: Duration) =
        next().put(key, body, length, timeout)

    override fun putIfAbsent(key: FinalKey, body: InputStream, length: Long, mediaType: String, timeout: Duration) =
        next().putIfAbsent(key, body, length, mediaType, timeout)

    override fun exists(key: FinalKey) = next().exists(key)

    override fun open(key: ObjectKey, range: ByteRange?) = next().open(key, range)

    override fun delete(key: TempKey) = next().delete(key)
    override fun deleteFinal(key: FinalKey) = next().deleteFinal(key)

    override fun deleteUploads(channelId: UUID, assetId: UUID) = next().deleteUploads(channelId, assetId)
}

/**
 * [source] 를 [count] 바이트까지만 읽게 하고 그 뒤에는 저장소가 끊긴 것처럼 실패한다.
 * 메시지는 Spring 이 클라이언트 끊김으로 보는 문구다. 저장소 쪽 실패를 그것으로 착각하면 안 된다.
 */
fun failingAfter(source: InputStream, count: Int): InputStream = object : FilterInputStream(source) {
    private var remaining = count

    override fun read(): Int = throw UnsupportedOperationException("한 바이트씩 읽지 않는다")

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (remaining == 0) throw IOException("Broken pipe")
        return super.read(buffer, offset, minOf(length, remaining)).also { remaining -= it }
    }
}
