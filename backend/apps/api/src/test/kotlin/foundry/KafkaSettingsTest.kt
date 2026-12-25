package foundry

import foundry.adapter.kafka.KafkaSettings
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class KafkaSettingsTest {
    @Test
    fun `topics and groups carry the environment name`() {
        val settings = KafkaSettings("127.0.0.1:9092,kafka-2.local:9093", "dev-1")
        assertEquals("content-foundry.dev-1.job.discovery.v1", settings.topic("job.discovery.v1"))
        assertEquals("content-foundry.dev-1.discovery-v1", settings.group("discovery-v1"))
    }

    /** 환경변수가 없으면 플레이스홀더가 값으로 들어온다. */
    @ParameterizedTest
    @ValueSource(strings = ["", "\${KAFKA_BOOTSTRAP_SERVERS}", "127.0.0.1", "127.0.0.1:9092,"])
    fun `bootstrap servers need a host and a port`(servers: String) {
        assertThrows(IllegalArgumentException::class.java) { KafkaSettings(servers, "dev") }
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "\${KAFKA_ENV}", "Dev", "1dev", "a.b"])
    fun `environment name follows the topic format`(env: String) {
        assertThrows(IllegalArgumentException::class.java) { KafkaSettings("127.0.0.1:9092", env) }
    }
}
