package foundry

import foundry.application.auth.PasswordHasher
import foundry.application.notification.IntakeIgnore
import foundry.application.notification.NotificationIntake
import foundry.application.notification.NotificationKind
import foundry.application.notification.NotificationRequest
import foundry.application.notification.NotificationRequests
import foundry.application.notification.PushStore
import foundry.application.notification.SubjectType
import foundry.support.PostgresApiTest
import foundry.support.TestUser
import foundry.support.addChannel
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.clearNotifications
import foundry.support.concurrently
import foundry.support.contentReady
import foundry.support.count
import foundry.support.reloginRequired
import foundry.support.subscribe
import foundry.support.whileFailing
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.IllegalTransactionStateException
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

/** P3-07: 요청 하나로 알림 하나와 구독마다 전송 하나를 만든다. Kafka 를 거치는 경로는 [NotificationKafkaTest] 가 본다. */
@PostgresApiTest
class NotificationIntakePostgresTest @Autowired constructor(
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val intake: NotificationIntake,
    private val requests: NotificationRequests,
    private val push: PushStore,
    transactions: PlatformTransactionManager,
) {
    private val transaction = TransactionTemplate(transactions)
    private lateinit var channel: UUID
    private lateinit var member: TestUser

    @BeforeEach
    fun createChannel() {
        jdbc.clearNotifications()
        channel = jdbc.addChannel()
        member = jdbc.addUser(passwords).also { jdbc.addMember(channel, it, "VIEWER") }
    }

    @Test
    fun `an event that comes twice makes one notification and one push per device`() {
        val devices = List(2) { push.subscribe(member) }
        val request = contentReady(channel)
        repeat(2) { assertEquals(null, intake.acceptEvent(request.eventId, request, null)) }
        assertStored(request.eventId, "ACCEPTED", deliveries = devices)
    }

    @Test
    fun `simultaneous copies of an event make one notification`() {
        val devices = List(2) { push.subscribe(member) }
        val request = contentReady(channel)
        concurrently(4) { intake.acceptEvent(request.eventId, request, null) }
        assertStored(request.eventId, "ACCEPTED", deliveries = devices)
    }

    /** inbox 는 나중에 정리될 수 있다. */
    @Test
    fun `a copy that comes after the inbox was cleaned makes nothing`() {
        val device = push.subscribe(member)
        val request = contentReady(channel)
        intake.acceptEvent(request.eventId, request, null)
        jdbc.sql("DELETE FROM inbox_events WHERE event_id = ?").param(request.eventId).update()
        intake.acceptEvent(request.eventId, request, null)
        assertStored(request.eventId, "ACCEPTED", deliveries = listOf(device))
    }

    @Test
    fun `only enabled members with a device receive it`() {
        val device = push.subscribe(member)
        push.subscribe(jdbc.addUser(passwords, admin = true))
        push.subscribe(jdbc.addUser(passwords, enabled = false).also { jdbc.addMember(channel, it, "OWNER") })
        jdbc.addMember(channel, jdbc.addUser(passwords), "OWNER")
        val request = contentReady(channel)
        intake.acceptEvent(request.eventId, request, null)
        assertStored(request.eventId, "ACCEPTED", deliveries = listOf(device))
    }

    @Test
    fun `account notifications go to enabled admins once`() {
        val device = push.subscribe(jdbc.addUser(passwords, admin = true))
        push.subscribe(member)
        push.subscribe(jdbc.addUser(passwords, admin = true, enabled = false))
        val request = reloginRequired()
        assertEquals(listOf(true, false), List(2) { transaction.execute { intake.accept(request) } })
        assertStored(request.eventId, inbox = null, deliveries = listOf(device))
        // 알릴 일을 만든 변경이 되돌려지면 알림도 없어야 한다
        assertThrows(IllegalTransactionStateException::class.java) { intake.accept(reloginRequired()) }
    }

    @ParameterizedTest
    @EnumSource(IntakeIgnore::class)
    fun `skipped events leave their reason only`(reason: IntakeIgnore) {
        val eventId = UUID.randomUUID()
        assertEquals(listOf(reason, null), List(2) { intake.acceptEvent(eventId, null, reason) })
        assertEquals(reason.name, inbox(eventId))
        assertEquals(0, jdbc.count("notifications WHERE event_id = ?", eventId))
    }

    @Test
    fun `an unknown channel is skipped`() {
        val request = contentReady(UUID.randomUUID())
        assertEquals(IntakeIgnore.CHANNEL_NOT_FOUND, intake.acceptEvent(request.eventId, request, null))
        assertEquals("CHANNEL_NOT_FOUND", inbox(request.eventId))
        assertEquals(0, jdbc.count("notifications"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["notifications", "push_deliveries"])
    fun `a failed write leaves nothing and the event can be accepted again`(table: String) {
        val device = push.subscribe(member)
        val request = contentReady(channel)
        jdbc.whileFailing("INSERT", table, if (table == "notifications") "NEW.event_id = '${request.eventId}'" else "true") {
            assertThrows(DataAccessException::class.java) { intake.acceptEvent(request.eventId, request, null) }
        }
        assertEquals(null, inbox(request.eventId))
        assertEquals(0, jdbc.count("notifications"))
        intake.acceptEvent(request.eventId, request, null)
        assertStored(request.eventId, "ACCEPTED", deliveries = listOf(device))
    }

    /** 생산자는 Kafka 가 아니라 outbox 에 적는다. */
    @Test
    fun `a request joins the change that caused it`() {
        val subject = UUID.randomUUID()
        fun request() = requests.request(channel, NotificationKind.PUBLISHED, SubjectType.CONTENT, subject, "trace")
        assertThrows(IllegalTransactionStateException::class.java) { request() }
        transaction.execute { status -> request().also { status.setRollbackOnly() } }
        assertEquals(0, jdbc.count("outbox_events WHERE channel_id = ?", channel))

        // 작업이 아니라 채널의 이벤트라 같은 대상으로 여러 번 요청할 수 있다
        val events = List(2) { transaction.execute { request() } }
        val rows = jdbc.sql(
            """
            SELECT event_id, topic_suffix || ' ' || partition_key || ' ' || event_type FROM outbox_events
            WHERE channel_id = ? AND job_id IS NULL
            """,
        ).param(channel).query { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getString(2) }.list().toMap()
        assertEquals(events.associateWith { "workflow.notifications.v1 $channel NOTIFICATION_REQUESTED" }, rows)
    }

    private fun assertStored(eventId: UUID, inbox: String?, deliveries: List<UUID>) {
        assertEquals(inbox, inbox(eventId))
        val id = jdbc.sql("SELECT id FROM notifications WHERE event_id = ?").param(eventId).query(UUID::class.java).single()
        val rows = jdbc.sql("SELECT subscription_id FROM push_deliveries WHERE notification_id = ? AND status = 'PENDING'")
            .param(id).query(UUID::class.java).list()
        assertEquals(deliveries.toSet(), rows.toSet())
    }

    private fun inbox(eventId: UUID): String? = jdbc
        .sql("SELECT COALESCE(reason, outcome) FROM inbox_events WHERE consumer_role = 'notification-v1' AND event_id = ?")
        .param(eventId).query(String::class.java).list().singleOrNull()
}
