package foundry.domainlayer.notification.adapter.`in`.kafka

import foundry.domainlayer.auth.adapter.out.security.BcryptPasswordHasher
import foundry.domainlayer.job.adapter.`in`.kafka.JobCommandListener
import foundry.domainlayer.job.adapter.`in`.kafka.jobCommandContainer
import foundry.domainlayer.job.application.service.ExecutionSlots
import foundry.domainlayer.job.application.service.JobAcceptance
import foundry.domainlayer.job.domain.model.JobType
import foundry.domainlayer.notification.application.port.out.PushStore
import foundry.domainlayer.notification.application.service.NotificationIntake
import foundry.domainlayer.notification.application.service.NotificationRequests
import foundry.domainlayer.notification.application.service.notificationEnvelope
import foundry.domainlayer.notification.domain.model.NotificationKind
import foundry.domainlayer.notification.domain.model.NotificationRequest
import foundry.domainlayer.notification.domain.model.SubjectType
import foundry.support.KafkaEnv
import foundry.support.Workflow
import foundry.support.WorkflowTest
import foundry.support.addChannel
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.clearNotifications
import foundry.support.contentReady
import foundry.support.count
import foundry.support.eventually
import foundry.support.noDeadLetters
import foundry.support.startRole
import foundry.support.subscribe
import foundry.support.whileFailing
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.kafka.event.ConsumerStoppedEvent
import org.springframework.kafka.listener.AcknowledgingMessageListener
import org.springframework.kafka.listener.KafkaMessageListenerContainer
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.json.JsonMapper
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private const val TOPIC = "workflow.notifications.v1"
private const val ROLE = "notification-v1"
private const val JOBS = "job.discovery.v1"

/** 알림 요청의 전달과 offset 확정. P3-07, P3-08. 저장 규칙은 `NotificationIntakePostgresTest` 가 본다. */
@WorkflowTest
@ExtendWith(OutputCaptureExtension::class)
class NotificationKafkaTest @Autowired constructor(
    private val workflow: Workflow,
    private val intake: NotificationIntake,
    private val requests: NotificationRequests,
    private val push: PushStore,
    private val acceptance: JobAcceptance,
    private val json: JsonMapper,
    transactions: PlatformTransactionManager,
) {
    private val transaction = TransactionTemplate(transactions)
    private val jdbc = workflow.jdbc
    private val env = KafkaEnv(TOPIC, JOBS)
    private val containers = mutableListOf<KafkaMessageListenerContainer<String, String>>()
    private lateinit var channel: UUID

    @BeforeEach
    fun reset() {
        workflow.reset()
        jdbc.clearNotifications()
        channel = jdbc.addChannel()
        push.subscribe(jdbc.addUser(BcryptPasswordHasher()).also { jdbc.addMember(channel, it, "VIEWER") })
    }

    @AfterEach
    fun stop() = containers.forEach { it.stop() }

    /** 앱이 만드는 relay 와 구독으로 요청부터 알림함까지 잇는다. */
    @Test
    fun `a request reaches the inbox through the orchestrator`() {
        val eventId = transaction.execute {
            requests.request(channel, NotificationKind.PUBLISHED, SubjectType.CONTENT, UUID.randomUUID(), "trace")
        }!!
        startRole(env, "orchestrator", "--foundry.relay.poll-interval=100ms").use {
            eventually { env.committed(ROLE).sum() == 1L }
        }
        assertEquals("SENT", workflow.outboxStatus(eventId))
        val record = env.records(TOPIC).single()
        assertEquals("$channel", record.key())
        assertEquals(workflow.envelope(eventId), record.value())
        assertEquals(mapOf(eventId to "ACCEPTED"), inbox())
        assertStoredOnce(eventId)
    }

    @Test
    fun `an event committed before its offset is stored once when it comes back`() {
        val request = contentReady(channel)
        env.send(TOPIC, 0, listOf(envelope(request)))
        val committed = CountDownLatch(1)
        val die = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val listener = NotificationListener(intake, json)
        val dying = consumer { record, _ ->
            listener.onMessage(record) {
                committed.countDown()
                die.await()
                error("종료")
            }
        }
        dying.setApplicationEventPublisher { if (it is ConsumerStoppedEvent) stopped.countDown() }
        dying.start()
        assertTrue(committed.await(10, TimeUnit.SECONDS))
        assertStoredOnce(request.eventId)
        dying.stop(false)
        die.countDown()
        // 연결을 닫은 뒤에는 offset 이 더 바뀌지 않는다
        assertTrue(stopped.await(10, TimeUnit.SECONDS))
        assertEquals(listOf(0L, 0L), env.committed(ROLE))

        consumer().start()
        eventually { env.committed(ROLE) == listOf(1L, 0L) }
        assertStoredOnce(request.eventId)
        assertEquals(mapOf(request.eventId to "ACCEPTED"), inbox())
    }

    /** 작업 명령과 달리 멈추지 않는다. 멈추면 멈췄다고 알릴 수단이 없다. */
    @Test
    fun `defective events do not hold back the ones behind them`(output: CapturedOutput) {
        val (unknown, last) = List(2) { contentReady(channel) }
        val defects = listOf(
            """{"payload":"PRIVATE-BODY""",
            envelope(contentReady(channel)).replace("NOTIFICATION_REQUESTED", "RESEARCH_COMPLETED"),
            envelope(contentReady(channel)).replace("eventId", "id"),
            envelope(unknown).replace("FIRST_REVIEW_READY", "FUTURE_KIND"),
        )
        env.send(TOPIC, 0, defects + envelope(last))
        val container = consumer()
        container.start()
        eventually { env.committed(ROLE) == listOf(5L, 0L) }
        assertTrue(container.isRunning)
        assertEquals(mapOf(unknown.eventId to "UNKNOWN_KIND", last.eventId to "ACCEPTED"), inbox())
        assertStoredOnce(last.eventId)
        val topic = env.settings.topic(TOPIC)
        listOf("record=$topic-0@0", "record=$topic-0@2", "eventId=${unknown.eventId} reason=UNKNOWN_KIND").forEach {
            assertTrue(it in output.all, it)
        }
        assertFalse("PRIVATE-BODY" in output.all)
    }

    /** P3-08. 알림을 저장하지 못하는 동안에도 작업 명령은 수락된다. */
    @Test
    fun `a failing notification keeps its offset and does not stop production`() {
        val (failing, behind, other) = List(3) { contentReady(channel) }
        env.send(TOPIC, 0, listOf(failing, behind).map(::envelope))
        env.send(TOPIC, 1, listOf(envelope(other)))
        val job = workflow.startRun()
        val started = CopyOnWriteArrayList<UUID>()
        val listener = JobCommandListener(JobType.DISCOVERY_RUN, json, ExecutionSlots(1), noDeadLetters, acceptance::accept) { accepted, slot ->
            started += accepted.id
            slot.release()
        }
        jdbc.whileFailing("INSERT", "notifications", "NEW.event_id = '${failing.eventId}'") {
            consumer().start()
            eventually { env.committed(ROLE) == listOf(0L, 1L) }
            env.send(JOBS, 0, listOf(workflow.envelope(job)))
            jobCommandContainer(env.settings, listener).also(containers::add).start()
            eventually { env.committed("discovery-v1").sum() == 1L }
            assertEquals("RUNNING", workflow.jobRow(job)["status"].asString())
            assertEquals(listOf(0L, 1L), env.committed(ROLE))
            assertEquals(mapOf(other.eventId to "ACCEPTED"), inbox())
        }
        eventually { env.committed(ROLE) == listOf(2L, 1L) }
        listOf(failing, behind, other).forEach { assertStoredOnce(it.eventId) }
        assertEquals(listOf(job.id), started)
    }

    private fun consumer(
        listener: AcknowledgingMessageListener<String, String> = NotificationListener(intake, json),
    ) = notificationContainer(env.settings, listener).also(containers::add)

    private fun envelope(request: NotificationRequest): String =
        json.writeValueAsString(notificationEnvelope(channel, request, "trace"))

    private fun assertStoredOnce(eventId: UUID) {
        assertEquals(1, jdbc.count("notifications WHERE event_id = ?", eventId))
        val deliveries = "push_deliveries d JOIN notifications n ON n.id = d.notification_id WHERE n.event_id = ?"
        assertEquals(1, jdbc.count(deliveries, eventId))
    }

    /** 이벤트별 `outcome` 또는 `reason`. */
    private fun inbox(): Map<UUID, String> = jdbc
        .sql("SELECT event_id, COALESCE(reason, outcome) FROM inbox_events WHERE consumer_role = ?").param(ROLE)
        .query { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getString(2) }.list().toMap()
}
