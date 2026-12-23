package foundry

import foundry.support.EnabledWithDockerOrOnCi
import foundry.support.readTopicManifest
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.NewTopic
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.serialization.StringDeserializer
import org.apache.kafka.common.serialization.StringSerializer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.kafka.KafkaContainer
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

/** P0-03: 명시적으로 만든 토픽에서 보낸 이벤트와 받은 이벤트의 key, partition, offset, 본문이 같다. */
@Testcontainers
@EnabledWithDockerOrOnCi
class KafkaRoundTripTest {
    @Test
    fun `event survives a round trip on declared topics`() {
        val topics = readTopicManifest().keys.map { "content-foundry.local.$it" }
        Admin.create(connection()).use { admin ->
            admin.createTopics(topics.map { NewTopic(it, 3, 1.toShort()) }).all().get(30, TimeUnit.SECONDS)
            assertEquals(topics.toSet(), admin.listTopics().names().get(10, TimeUnit.SECONDS))
        }
        val eventId = UUID.randomUUID().toString()
        val channelId = UUID.randomUUID()
        val event = """
            {"schemaVersion":1,"eventId":"$eventId","eventType":"LOCAL_SMOKE","occurredAt":"${Instant.now()}",
            "traceId":"$eventId","channelId":"$channelId","aggregateType":"CHANNEL","aggregateId":"$channelId",
            "subjectVersion":0,"payload":{}}
        """.trimIndent()
        val sent = KafkaProducer(connection() + ("acks" to "all"), StringSerializer(), StringSerializer()).use {
            it.send(ProducerRecord("content-foundry.local.workflow.events.v1", channelId.toString(), event))
                .get(10, TimeUnit.SECONDS)
        }
        KafkaConsumer(connection() + ("enable.auto.commit" to false), StringDeserializer(), StringDeserializer()).use {
            val partition = TopicPartition(sent.topic(), sent.partition())
            it.assign(listOf(partition))
            it.seek(partition, sent.offset())
            val deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos()
            val received = generateSequence {
                if (System.nanoTime() < deadline) it.poll(Duration.ofMillis(250)) else null
            }.flatMap { records -> records.records(partition) }.first()
            assertEquals(sent.offset(), received.offset())
            assertEquals(channelId.toString(), received.key())
            assertEquals(event, received.value())
        }
    }

    @Test
    fun `undeclared topics are not created`() {
        KafkaProducer(connection() + ("max.block.ms" to 3_000), StringSerializer(), StringSerializer()).use {
            assertThrows(ExecutionException::class.java) {
                it.send(ProducerRecord("content-foundry.local.undeclared", "value")).get(10, TimeUnit.SECONDS)
            }
        }
    }

    private fun connection() = mapOf<String, Any>("bootstrap.servers" to kafka.bootstrapServers)

    companion object {
        @Container
        @JvmStatic
        val kafka: KafkaContainer = KafkaContainer("apache/kafka:4.3.1")
            .withEnv("KAFKA_AUTO_CREATE_TOPICS_ENABLE", "false")
    }
}
