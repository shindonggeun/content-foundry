package foundry.domainlayer.notification.adapter.out.push

import foundry.domainlayer.notification.application.port.out.PushGateway
import foundry.domainlayer.notification.application.port.out.PushMessage
import foundry.domainlayer.notification.application.port.out.PushOutcome
import foundry.domainlayer.notification.application.port.out.PushTarget
import foundry.domainlayer.notification.domain.model.PushEndpoints
import foundry.global.error.kinds
import org.slf4j.LoggerFactory
import tools.jackson.core.JacksonException
import tools.jackson.databind.json.JsonMapper
import java.io.ByteArrayOutputStream
import java.net.ConnectException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpConnectTimeoutException
import java.net.http.HttpRequest
import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpResponse
import java.net.http.HttpResponse.BodyHandlers
import java.security.GeneralSecurityException
import java.time.Duration
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** 암호화하면 100바이트쯤 는다. 푸시 서비스는 4096바이트까지 받는다. */
private const val MAX_PLAINTEXT_BYTES = 3_000
private const val MAX_ERROR_BYTES = 2_048

/** 운영에서 쓰는 게이트웨이. 정해 둔 푸시 서비스로만 보낸다. */
internal fun webPushGateway(signer: VapidSigner, requestTimeout: Duration): PushGateway =
    WebPushGateway(signer, requestTimeout, PushEndpoints::allows)

/**
 * RFC 8030 푸시 요청. 주소, 키, `Authorization`, 응답 본문은 로그에 남기지 않는다.
 *
 * [allows] 는 테스트가 127.0.0.1 의 가짜 서버로 보낼 때만 바꾼다. 설정이나 프로필로 바꾸는 길은 없다.
 */
internal class WebPushGateway(
    private val signer: VapidSigner,
    private val requestTimeout: Duration,
    private val allows: (URI) -> Boolean,
) : PushGateway {
    private val log = LoggerFactory.getLogger(javaClass)
    private val json = JsonMapper.builder().build()

    // 따라가면 허용하지 않은 주소로 요청이 나간다
    private val client = HttpClient.newBuilder()
        .followRedirects(HttpClient.Redirect.NEVER)
        .connectTimeout(Duration.ofSeconds(5))
        .build()

    override fun send(target: PushTarget, message: PushMessage, ttl: Duration): PushOutcome {
        val endpoint = URI(target.endpoint)
        if (!allows(endpoint)) return PushOutcome.Rejected("ENDPOINT_NOT_ALLOWED")
        val plaintext = json.writeValueAsBytes(message)
        if (plaintext.size > MAX_PLAINTEXT_BYTES) return PushOutcome.Rejected("PAYLOAD_TOO_LARGE")
        val body = try {
            WebPushEncryption.encrypt(plaintext, target.p256dh, target.auth)
        } catch (failure: IllegalArgumentException) {
            return encryptionFailed(failure)
        } catch (failure: GeneralSecurityException) {
            return encryptionFailed(failure)
        }
        val request = HttpRequest.newBuilder(endpoint)
            .header("Authorization", signer.authorization(endpoint))
            .header("Content-Type", "application/octet-stream")
            .header("Content-Encoding", "aes128gcm")
            .header("TTL", ttl.toSeconds().coerceAtLeast(1).toString())
            .header("Urgency", "normal")
            // 아직 전달되지 않은 같은 알림을 대체한다. 암호화되지 않으므로 뜻이 없는 값만 넣는다
            .header("Topic", message.id.toString().replace("-", ""))
            .POST(BodyPublishers.ofByteArray(body))
            .build()
        return exchange(request)
    }

    /** `HttpRequest.timeout` 은 응답 헤더까지만 본다. 본문에서 멈춘 서버가 스레드를 잡지 않게 전체 시간을 센다. */
    private fun exchange(request: HttpRequest): PushOutcome {
        val head = ByteArrayOutputStream()
        val exchange = client.sendAsync(
            request,
            BodyHandlers.ofByteArrayConsumer { chunk ->
                chunk.ifPresent { head.write(it, 0, minOf(it.size, MAX_ERROR_BYTES - head.size())) }
            },
        )
        return try {
            outcome(exchange.get(requestTimeout.toNanos(), TimeUnit.NANOSECONDS), head)
        } catch (_: TimeoutException) {
            PushOutcome.Retry("NO_RESPONSE", after = null)
        } catch (failure: ExecutionException) {
            val cause = failure.cause ?: failure
            log.warn("푸시 요청이 끝나지 않았습니다 cause={}", cause.kinds())
            val connected = cause !is ConnectException && cause !is HttpConnectTimeoutException
            PushOutcome.Retry(if (connected) "NO_RESPONSE" else "CONNECT_FAILED", after = null)
        } finally {
            // 이미 끝났으면 아무 일도 하지 않는다. 종료하려고 끼어든 경우에도 연결을 끊는다
            exchange.cancel(true)
        }
    }

    private fun outcome(response: HttpResponse<Void>, head: ByteArrayOutputStream): PushOutcome {
        val status = response.statusCode()
        if (status in 200..299) return PushOutcome.Delivered
        if (status == 404 || status == 410) return PushOutcome.Gone
        val code = "HTTP_$status" + reason(head.toByteArray())?.let { "_$it" }.orEmpty()
        if (status == 429 || status >= 500) {
            // HTTP 날짜 형식은 서버 시계와 맞춰야 해서 초 형식만 따른다
            val after = response.headers().firstValue("Retry-After").orElse(null)?.takeIf(SECONDS::matches)
            return PushOutcome.Retry(code, after?.let { Duration.ofSeconds(it.toLong()) })
        }
        if (status == 401 || status == 403) log.error("푸시 서비스가 서버 인증을 거절했습니다. PUSH_VAPID_* 를 확인합니다 code={}", code)
        return PushOutcome.Rejected(code)
    }

    /** Apple 이 알려 주는 오류 이름. 본문의 다른 값은 구독 주소가 섞일 수 있어 버린다. */
    private fun reason(body: ByteArray): String? = try {
        json.readTree(body).path("reason").takeIf { it.isString }?.stringValue()?.takeIf(REASON::matches)
    } catch (_: JacksonException) {
        null
    }

    private fun encryptionFailed(failure: Exception): PushOutcome {
        log.warn("푸시 본문을 암호화하지 못했습니다 cause={}", failure.kinds())
        return PushOutcome.Rejected("ENCRYPTION_FAILED")
    }

    private companion object {
        val REASON = Regex("[A-Za-z]{1,40}")
        val SECONDS = Regex("[0-9]{1,9}")
    }
}
