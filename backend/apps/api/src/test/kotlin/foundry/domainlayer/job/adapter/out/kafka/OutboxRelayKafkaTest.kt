package foundry.domainlayer.job.adapter.out.kafka

import foundry.domainlayer.job.adapter.`in`.kafka.JobCommandListener
import foundry.domainlayer.job.adapter.`in`.kafka.jobCommandContainer
import foundry.domainlayer.job.adapter.out.persistence.CLAIM_DUE_SQL
import foundry.domainlayer.job.application.port.out.ClaimedEvent
import foundry.domainlayer.job.application.port.out.EventPublisher
import foundry.domainlayer.job.application.port.out.OutboxStore
import foundry.domainlayer.job.application.service.ExecutionSlots
import foundry.domainlayer.job.application.service.JobAcceptance
import foundry.domainlayer.job.application.service.OutboxRelay
import foundry.domainlayer.job.domain.model.JobType
import foundry.support.Contracts
import foundry.support.KafkaEnv
import foundry.support.Workflow
import foundry.support.WorkflowTest
import foundry.support.concurrently
import foundry.support.eventually
import foundry.support.noDeadLetters
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

private const val TOPIC = "job.discovery.v1"
private val CLAIM_TTL = Duration.ofSeconds(60)

/** outbox 발행. P1-02, P1-03 */
@WorkflowTest
@ExtendWith(OutputCaptureExtension::class)
class OutboxRelayKafkaTest @Autowired constructor(
    private val workflow: Workflow,
    private val outbox: OutboxStore,
    private val acceptance: JobAcceptance,
    private val json: JsonMapper,
) {
    private val env = KafkaEnv(TOPIC)
    private val publisher = KafkaEventPublisher(env.settings)

    @BeforeEach
    fun reset() = workflow.reset()

    @AfterEach
    fun close() = publisher.destroy()

    /** relay 에는 정리 코드가 없어, 예외로 끝난 시점의 DB 와 브로커가 그때 종료된 것과 같다. */
    private class Killed : RuntimeException()

    /** P1-02 */
    @Test
    fun `a relay that dies before sending leaves the command to the next one`() {
        val job = workflow.startRun()
        val eventId = workflow.eventId(job)
        assertThrows(Killed::class.java) { relay({ _, _ -> throw Killed() }).publishDue() }
        assertEquals("PENDING", workflow.outboxStatus(eventId))
        assertEquals(0, env.records(TOPIC).size)

        assertEquals(0, relay().publishDue(), "claim 이 살아 있으면 다른 relay 가 잡지 않는다")
        workflow.expireClaims()
        assertEquals(1, relay().publishDue())

        val record = env.records(TOPIC).single()
        assertEquals("$eventId", eventId(record.value()))
        assertEquals("${job.id}", record.key())
        assertEquals(workflow.envelope(job), record.value(), "저장된 봉투를 그대로 보낸다")
        assertEquals(0, record.headers().count())
        assertEquals("SENT", workflow.outboxStatus(eventId))
        assertEquals(0, relay().publishDue(), "보낸 행은 다시 보내지 않는다")
    }

    /** P1-03 */
    @Test
    fun `a relay that dies after the broker ack repeats the event and the job starts once`() {
        val job = workflow.startRun()
        val eventId = workflow.eventId(job)
        val dying = EventPublisher { events, within ->
            assertEquals(setOf(eventId), publisher.publish(events, within))
            throw Killed()
        }
        assertThrows(Killed::class.java) { relay(dying).publishDue() }
        assertEquals("PENDING", workflow.outboxStatus(eventId))
        workflow.expireClaims()
        assertEquals(1, relay().publishDue())
        assertEquals("SENT", workflow.outboxStatus(eventId))
        val records = env.records(TOPIC)
        assertEquals(listOf("$eventId", "$eventId"), records.map { eventId(it.value()) })

        val started = CopyOnWriteArrayList<UUID>()
        val listener = JobCommandListener(JobType.DISCOVERY_RUN, json, ExecutionSlots(1), noDeadLetters, acceptance::accept) { accepted, slot ->
            started += accepted.id
            slot.release()
        }
        val container = jobCommandContainer(env.settings, listener)
        container.start()
        try {
            eventually { env.committed("discovery-v1").sum() == 2L }
        } finally {
            container.stop()
        }
        assertEquals(mapOf(eventId to "ACCEPTED"), workflow.inbox())
        assertEquals(listOf(job.id), started)
        assertEquals(1, workflow.jobRow(job)["attempt"].asInt())
        assertEquals(1, workflow.attempts(job))
    }

    /** 없는 토픽은 max.block.ms 만큼 막은 뒤 실패한다. 행마다 막으면 다섯 건이 전송 시간 20초를 다 쓴다. */
    @Test
    fun `events without a topic do not hold back the ones behind them`(output: CapturedOutput) {
        val missing = List(5) { workflow.addEvent("job.research.v1") }
        val lost = missing.first()
        val job = workflow.startRun()
        assertEquals(6, relay().publishDue())
        assertEquals(setOf("PENDING"), missing.map(workflow::outboxStatus).toSet())
        assertEquals("SENT", workflow.outboxStatus(workflow.eventId(job)))
        assertEquals(1, env.records(TOPIC).size)
        assertTrue("eventId=$lost topic=${env.settings.topic("job.research.v1")}" in output.all)
        assertTrue(workflow.envelope(lost).take(40) !in output.all, "본문을 로그에 남기지 않는다")
    }

    @Test
    fun `events not started within the window are not sent`() {
        workflow.startRun()
        val events = outbox.claimDue(UUID.randomUUID(), 20, CLAIM_TTL)
        assertEquals(emptySet<UUID>(), publisher.publish(events, Duration.ZERO))
        assertEquals(0, env.records(TOPIC).size)
    }

    @Test
    fun `concurrent relays never claim the same event`() {
        val events = List(60) { workflow.addEvent(TOPIC) }
        val claimed = concurrently(4) {
            generateSequence { outbox.claimDue(UUID.randomUUID(), 7, CLAIM_TTL).ifEmpty { null } }
                .flatten().map(ClaimedEvent::eventId).toList()
        }
        assertEquals(events.sorted(), claimed.flatten().sorted())
    }

    @Test
    fun `only the claim that holds the event marks it sent`() {
        val eventId = workflow.addEvent(TOPIC)
        val (old, current) = List(2) { UUID.randomUUID() }
        assertEquals(1, outbox.claimDue(old, 20, CLAIM_TTL).size)
        assertEquals(0, outbox.claimDue(current, 20, CLAIM_TTL).size)
        workflow.expireClaims()
        assertEquals(1, outbox.claimDue(current, 20, CLAIM_TTL).size)

        assertEquals(0, outbox.markSent(old, listOf(eventId)))
        assertEquals("PENDING", workflow.outboxStatus(eventId))
        // 만료됐어도 아무도 다시 잡지 않았으면 broker ACK 를 기록한다
        workflow.expireClaims()
        assertEquals(1, outbox.markSent(current, listOf(eventId)))
        assertEquals("SENT", workflow.outboxStatus(eventId))
        assertEquals(0, outbox.markSent(current, listOf(eventId)))
    }

    @Test
    fun `an event is not claimed before it is available`() {
        val eventId = workflow.addEvent(TOPIC)
        workflow.jdbc.sql("UPDATE outbox_events SET available_at = CURRENT_TIMESTAMP + INTERVAL '1 hour' WHERE event_id = ?")
            .param(eventId).update()
        assertEquals(0, outbox.claimDue(UUID.randomUUID(), 20, CLAIM_TTL).size)
    }

    /** 보낸 행이 쌓여도 PENDING 만 순서대로 읽는다. */
    @Test
    fun `claiming uses the partial index`() {
        val pending = workflow.addEvent(TOPIC)
        workflow.jdbc.sql(
            """
            INSERT INTO outbox_events (event_id, channel_id, topic_suffix, partition_key, event_type, envelope, status, sent_at)
            SELECT id, channel_id, topic_suffix, partition_key, event_type,
                jsonb_set(envelope, '{eventId}', to_jsonb(id::text)), 'SENT', CURRENT_TIMESTAMP
            FROM outbox_events, LATERAL (SELECT gen_random_uuid() AS id FROM generate_series(1, 5000)) sent
            WHERE event_id = ?
            """,
        ).param(pending).update()
        workflow.jdbc.sql("ANALYZE outbox_events").update()
        val plan = workflow.jdbc.sql("EXPLAIN $CLAIM_DUE_SQL")
            .param("token", UUID.randomUUID()).param("limit", 20).param("ttlSeconds", 60)
            .query(String::class.java).list().joinToString("\n")
        assertTrue("Index Scan using outbox_events_pending_idx" in plan, plan)
        assertTrue("Sort" !in plan, plan)
    }

    private fun relay(publisher: EventPublisher = this.publisher) = OutboxRelay(outbox, publisher, 20, CLAIM_TTL)

    private fun eventId(envelope: String) = Contracts.json.readTree(envelope)["eventId"].asString()
}
