package foundry.domainlayer.notification.adapter.out.metrics

import foundry.domainlayer.notification.application.port.out.PushGateway
import foundry.domainlayer.notification.application.port.out.PushMessage
import foundry.domainlayer.notification.application.port.out.PushOutcome
import foundry.domainlayer.notification.application.port.out.PushTarget
import foundry.domainlayer.notification.domain.model.NotificationKind
import foundry.global.metrics.ExternalCallMetrics
import foundry.support.parseScrape
import foundry.support.value
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.UUID

class MeteredPushGatewayTest {
    @Test
    fun `only the bounded outcome is reported and results and exceptions pass through`() {
        val registry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
        val secret = "secret-canary"
        val failure = IllegalStateException(secret)
        val target = PushTarget(secret, secret, secret)
        val message = PushMessage(UUID.randomUUID(), NotificationKind.PUBLISHED)
        fun send(result: PushOutcome?): PushOutcome {
            val gateway = PushGateway { _, _, _ -> result ?: throw failure }
            return MeteredPushGateway(gateway, ExternalCallMetrics(registry)).send(target, message, Duration.ofSeconds(30))
        }
        listOf(PushOutcome.Delivered, PushOutcome.Gone, PushOutcome.Rejected(secret), PushOutcome.Retry(secret, null))
            .forEach { assertSame(it, send(it)) }
        assertSame(failure, assertThrows(IllegalStateException::class.java) { send(null) })
        val scrape = registry.scrape()
        assertFalse(secret in scrape)
        val series = parseScrape(scrape)
        listOf("ok", "not_found", "rejected", "unavailable", "error").forEach {
            assertEquals(1.0, series.value("foundry_external_call_seconds_count", "target" to "web_push", "operation" to "send", "outcome" to it))
        }
    }
}
