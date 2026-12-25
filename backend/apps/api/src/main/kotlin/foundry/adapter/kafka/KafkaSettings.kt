package foundry.adapter.kafka

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * 기본값을 두지 않는다. relay 와 worker 의 [env] 가 다르면 outbox 는 SENT 이고 lag 도 0 인데 작업이 READY 로 남는다.
 */
@ConfigurationProperties("foundry.kafka")
class KafkaSettings(val bootstrapServers: String, private val env: String) {
    init {
        // 값이 없으면 플레이스홀더 문자열이 그대로 들어온다
        require(SERVERS.matches(bootstrapServers)) { "KAFKA_BOOTSTRAP_SERVERS 는 host:port 를 쉼표로 이은 값이어야 합니다" }
        require(ENV.matches(env)) { "KAFKA_ENV 는 소문자로 시작하고 소문자, 숫자, - 로 된 32자 이하여야 합니다" }
    }

    fun topic(suffix: String) = "content-foundry.$env.$suffix"

    fun group(consumerRole: String) = "content-foundry.$env.$consumerRole"

    private companion object {
        val SERVERS = Regex("[A-Za-z0-9.-]+:[0-9]+(,[A-Za-z0-9.-]+:[0-9]+)*")
        val ENV = Regex("[a-z][a-z0-9-]{0,31}")
    }
}

/** 로그에 남길 예외 종류. 메시지에는 행이나 본문의 값이 섞일 수 있어 적지 않는다. */
internal fun Throwable.kinds(): String = generateSequence(this) { it.cause }.joinToString(" <- ") { it.javaClass.simpleName }
