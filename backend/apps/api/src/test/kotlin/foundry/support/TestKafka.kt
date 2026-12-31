package foundry.support

import foundry.global.kafka.KafkaSettings
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.AlterConfigOp
import org.apache.kafka.clients.admin.ConfigEntry
import org.apache.kafka.clients.admin.NewTopic
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.config.ConfigResource
import org.apache.kafka.common.serialization.ByteArraySerializer
import org.apache.kafka.common.serialization.StringDeserializer
import org.apache.kafka.common.serialization.StringSerializer
import org.junit.jupiter.api.Assertions.assertTrue
import org.springframework.kafka.event.ConsumerStoppedEvent
import org.springframework.kafka.listener.KafkaMessageListenerContainer
import org.testcontainers.kafka.KafkaContainer
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 새 Kafka 컨테이너. Testcontainers 는 컨테이너를 띄운 뒤 시작 스크립트를 넣는데, 다 쓰기 전에 실행되면 126 으로 끝난다.
 * 다시 띄우지 않으면 같은 컨텍스트를 쓰는 시험이 모두 실패한다.
 */
fun newKafka(): KafkaContainer =
    KafkaContainer("apache/kafka:4.3.1").withEnv("KAFKA_AUTO_CREATE_TOPICS_ENABLE", "false").withStartupAttempts(3)

/** 처음 쓸 때 시작하고 JVM 이 끝나면 지워진다. */
object TestKafka {
    private val container by lazy { newKafka().apply { start() } }

    val bootstrapServers: String get() = container.bootstrapServers
}

/** 환경 이름이 매번 달라 테스트끼리 토픽과 그룹을 나눠 쓰지 않는다. [topics] 는 파티션 2개로 만든다. */
class KafkaEnv(vararg topics: String) {
    val name = "t${UUID.randomUUID().toString().take(8)}"
    val settings = KafkaSettings(TestKafka.bootstrapServers, name)
    private val connection = mapOf<String, Any>("bootstrap.servers" to TestKafka.bootstrapServers)

    init {
        create(*topics)
    }

    fun create(vararg topics: String, configs: Map<String, String> = emptyMap()) {
        Admin.create(connection).use { admin ->
            val created = topics.map { NewTopic(settings.topic(it), 2, 1.toShort()).configs(configs) }
            admin.createTopics(created).all().get(30, TimeUnit.SECONDS)
        }
    }

    /** 이미 있는 토픽의 설정을 바꾼다. */
    fun configure(topic: String, name: String, value: String) {
        Admin.create(connection).use { admin ->
            val change = AlterConfigOp(ConfigEntry(name, value), AlterConfigOp.OpType.SET)
            val resource = ConfigResource(ConfigResource.Type.TOPIC, settings.topic(topic))
            admin.incrementalAlterConfigs(mapOf(resource to listOf(change))).all().get(30, TimeUnit.SECONDS)
        }
    }

    /** relay 를 거치지 않고 정한 파티션에 넣는다. */
    fun send(topic: String, partition: Int, values: List<String>) = sendBytes(topic, partition, values.map(String::toByteArray))

    /** 크기는 토픽의 상한만 막는다. */
    fun sendBytes(topic: String, partition: Int, values: List<ByteArray>) {
        val unlimited = connection + ("max.request.size" to Int.MAX_VALUE)
        KafkaProducer(unlimited, StringSerializer(), ByteArraySerializer()).use { producer ->
            values.map { producer.send(ProducerRecord(settings.topic(topic), partition, "key", it)) }
                .forEach { it.get(10, TimeUnit.SECONDS) }
        }
    }

    /** 토픽의 모든 레코드. 그룹 없이 읽으므로 확정 offset 에 영향을 주지 않는다. */
    fun records(topic: String): List<ConsumerRecord<String, String>> =
        KafkaConsumer(connection + ("enable.auto.commit" to false), StringDeserializer(), StringDeserializer()).use {
            val partitions = List(2) { index -> TopicPartition(settings.topic(topic), index) }
            it.assign(partitions)
            it.seekToBeginning(partitions)
            val end = it.endOffsets(partitions)
            val deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos()
            buildList {
                while (partitions.any { partition -> it.position(partition) < end.getValue(partition) }) {
                    check(System.nanoTime() < deadline) { "토픽을 끝까지 읽지 못했습니다" }
                    addAll(it.poll(Duration.ofMillis(100)))
                }
            }
        }

    /** 브로커에 확정된 파티션별 offset. 확정한 적이 없으면 0 이다. */
    fun committed(consumerRole: String): List<Long> = Admin.create(connection).use { admin ->
        val offsets = admin.listConsumerGroupOffsets(settings.group(consumerRole))
            .partitionsToOffsetAndMetadata().get(10, TimeUnit.SECONDS)
            .entries.associate { (partition, offset) -> partition.partition() to offset?.offset() }
        List(2) { offsets[it] ?: 0L }
    }
}

/** 앱이 만드는 구독을 테스트가 직접 시작하고 멈춘다. */
class TestConsumer(val container: KafkaMessageListenerContainer<String, String>) {
    private val stopped = CountDownLatch(1)

    /** 컨테이너가 알린 이벤트. 순서대로다. */
    val events = CopyOnWriteArrayList<Any>()

    init {
        container.setApplicationEventPublisher {
            events += it
            if (it is ConsumerStoppedEvent) stopped.countDown()
        }
    }

    /** 연결을 닫을 때까지 기다린다. 그 뒤에는 offset 이 더 바뀌지 않는다. */
    fun awaitStopped() = assertTrue(stopped.await(10, TimeUnit.SECONDS))
}
