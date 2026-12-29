package foundry

import foundry.application.notification.NotificationIntake
import foundry.application.notification.NotificationKind
import foundry.application.notification.NotificationRequest
import foundry.application.notification.PushSubscriptions
import foundry.application.notification.SubscriptionRequest
import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.domain.model.Actor
import foundry.global.error.UnprocessableRequestException
import foundry.support.Contracts
import foundry.support.PostgresApiTest
import foundry.support.TestDevice
import foundry.support.TestSession
import foundry.support.TestUser
import foundry.support.TestVapid
import foundry.support.addChannel
import foundry.support.addMember
import foundry.support.addUser
import foundry.support.allowingFutureKind
import foundry.support.assertError
import foundry.support.clearNotifications
import foundry.support.concurrently
import foundry.support.contentReady
import foundry.support.count
import foundry.support.errorWithoutTraceId
import foundry.support.notificationId
import foundry.support.reloginRequired
import foundry.support.request
import foundry.support.startApi
import foundry.support.whileDeleting
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import java.net.http.HttpResponse
import java.util.UUID

private const val INBOX = "/api/v1/notifications"
private const val SETTINGS = "/api/v1/notification-settings"
private const val DEVICES = "/api/v1/push-subscriptions"

/** 알림함, 설정, 기기 등록. P3-10, P3-11 의 등록, P3-12 의 설정 */
@PostgresApiTest
class NotificationApiPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val intake: NotificationIntake,
    transactions: PlatformTransactionManager,
) {
    private val transaction = TransactionTemplate(transactions)
    private lateinit var channel: UUID
    private lateinit var member: TestUser
    private lateinit var session: TestSession

    @BeforeEach
    fun createMember() {
        jdbc.clearNotifications()
        channel = jdbc.addChannel()
        member = jdbc.addUser(passwords).also { jdbc.addMember(channel, it, "VIEWER") }
        session = member.openSession(port)
    }

    @Test
    fun `a member sees the notification and reads it for themself`() {
        val request = contentReady(channel)
        val id = notify(request)
        val item = inbox(session).single()
        val expected = mapOf(
            "notificationId" to "$id", "kind" to "FIRST_REVIEW_READY", "channelId" to "$channel",
            "subjectType" to "CONTENT", "subjectId" to "${request.subjectId}", "text" to request.kind.text,
        )
        assertEquals(expected, expected.mapValues { (name, _) -> item[name].asString() })
        assertTrue(item["readAt"].isNull)

        val read = markRead(session, id).ok("Notification")
        assertTrue(read["readAt"].isString)
        assertEquals(read, markRead(session, id).ok("Notification"), "처음 읽은 시각을 유지한다")
        assertEquals(listOf(read), inbox(session))

        val colleague = jdbc.addUser(passwords).also { jdbc.addMember(channel, it, "OWNER") }.openSession(port)
        assertTrue(inbox(colleague).single()["readAt"].isNull, "읽음은 사용자마다 따로다")
    }

    @Test
    fun `simultaneous reads keep one time`() {
        val id = notify(contentReady(channel))
        assertEquals(1, concurrently(4) { markRead(session, id).ok("Notification") }.toSet().size)
        assertEquals(1, jdbc.count("notification_reads WHERE notification_id = ?", id))
    }

    @Test
    fun `reading a notification that is being cleaned up finds nothing`() {
        val id = notify(contentReady(channel))
        val response = whileDeleting("notifications", id) { markRead(session, id) }
        assertError(404, "RESOURCE_NOT_FOUND", response)
    }

    /** 종류를 더한 버전에서 되돌렸다. 쪽을 나눈 목록도 끊기지 않는다. */
    @Test
    fun `kinds this version does not know are left out`() = jdbc.allowingFutureKind("notifications") {
        val ids = List(4) { notify(contentReady(channel)) }
        jdbc.sql("UPDATE notifications SET kind = 'FUTURE_KIND' WHERE id IN (?, ?)").params(ids[1], ids[2]).update()
        assertEquals(listOf(ids[3], ids[0]).map { "$it" }, inbox(session).map { it["notificationId"].asString() })
        assertTrue(page(session, "limit=2")["nextCursor"].isNull)
        assertHidden(session, ids[1])
        assertEquals(0, jdbc.count("notification_reads"))
    }

    /** 볼 수 없는 알림과 없는 알림의 응답은 같다. */
    @Test
    fun `losing the channel hides its notifications at once`() {
        val id = notify(contentReady(channel))
        val outsider = jdbc.addUser(passwords, admin = true).openSession(port)
        assertEquals(emptyList<JsonNode>(), inbox(outsider), "관리자도 멤버가 아니면 채널 알림을 볼 수 없다")
        assertHidden(outsider, id)

        markRead(session, id).ok("Notification")
        jdbc.sql("DELETE FROM channel_members WHERE user_id = ?").param(member.id).update()
        assertEquals(emptyList<JsonNode>(), inbox(session))
        assertHidden(session, id)

        // 나중에 들어온 멤버는 앞선 알림도 본다
        jdbc.addMember(channel, member, "VIEWER")
        assertEquals(1, inbox(session).size)
    }

    @Test
    fun `only admins see account notifications`() {
        val id = notify(reloginRequired())
        assertEquals(emptyList<JsonNode>(), inbox(session))
        assertHidden(session, id)

        val admin = jdbc.addUser(passwords, admin = true)
        val adminSession = admin.openSession(port)
        val item = inbox(adminSession).single()
        assertEquals(listOf("RELOGIN_REQUIRED", "NONE"), listOf(item["kind"].asString(), item["subjectType"].asString()))
        assertTrue(item["channelId"].isNull && item["subjectId"].isNull)
        markRead(adminSession, id).ok("Notification")
        jdbc.sql("UPDATE users SET is_admin = false WHERE id = ?").param(admin.id).update()
        assertEquals(emptyList<JsonNode>(), inbox(adminSession))
        assertHidden(adminSession, id)
    }

    @Test
    fun `pages follow one another without gaps`() {
        val ids = List(5) { notify(contentReady(channel)) }
        // 같은 시각에 만든 알림은 ID 로 가른다
        jdbc.sql("UPDATE notifications SET created_at = '2026-12-27T00:00:00.123456Z' WHERE id IN (?, ?)")
            .params(ids[0], ids[1]).update()
        val pages = generateSequence(page(session, "limit=2")) { previous ->
            previous["nextCursor"].takeUnless { it.isNull }?.let { page(session, "limit=2&cursor=${it.asString()}") }
        }.toList()
        assertEquals(listOf(2, 2, 1), pages.map { it["items"].size() })
        val seen = pages.flatMap { it["items"].values() }.map { it["notificationId"].asString() }
        assertEquals(inbox(session).map { it["notificationId"].asString() }, seen)
        assertEquals(ids.map { "$it" }.toSet(), seen.toSet())
        assertEquals(ids.last().toString(), seen.first())

        listOf("cursor=x" to "cursor", "limit=0" to "limit", "limit=101" to "limit").forEach { (query, name) ->
            assertError(400, "VALIDATION_FAILED", get(session, "$INBOX?$query"), name)
        }
        assertError(400, "VALIDATION_FAILED", put(session, "$INBOX/x/read"), "notificationId")
    }

    /** P3-12 */
    @Test
    fun `muted kinds stay in the inbox`() {
        assertEquals(emptyList<String>(), mutedKinds())
        listOf("PUBLISHED", "FIRST_REVIEW_READY", "PUBLISHED").forEach {
            assertEquals(204, put(session, "$SETTINGS/muted-kinds/$it").statusCode())
        }
        assertEquals(listOf("FIRST_REVIEW_READY", "PUBLISHED"), mutedKinds())
        notify(contentReady(channel))
        assertEquals(1, inbox(session).size)

        repeat(2) { assertEquals(204, delete(session, "$SETTINGS/muted-kinds/PUBLISHED").statusCode()) }
        assertEquals(listOf("FIRST_REVIEW_READY"), mutedKinds())
        assertError(400, "VALIDATION_FAILED", put(session, "$SETTINGS/muted-kinds/NEWS"), "kind")
        assertError(400, "VALIDATION_FAILED", delete(session, "$SETTINGS/muted-kinds/published"), "kind")
        jdbc.allowingFutureKind("notification_mutes") {
            jdbc.sql("INSERT INTO notification_mutes (user_id, kind) VALUES (?, 'FUTURE_KIND')").param(member.id).update()
            assertEquals(listOf("FIRST_REVIEW_READY"), mutedKinds())
        }
    }

    /** P3-12 */
    @Test
    fun `quiet hours are kept as written`() {
        val path = "$SETTINGS/quiet-hours"
        assertTrue(settings()["quietHours"].isNull)
        listOf(hours("23:00", "07:05"), hours("00:00", "23:59", "America/New_York")).forEach { body ->
            repeat(2) { assertEquals(Contracts.json.readTree(body), put(session, path, body).ok("QuietHours")) }
            assertEquals(Contracts.json.readTree(body), settings()["quietHours"])
        }
        val kept = settings()
        assertError(422, "UNPROCESSABLE_REQUEST", put(session, path, hours("07:00", "07:00")), "/end")
        val unknownZone = put(session, path, hours("07:00", "07:00", "Mars/Olympus"))
        assertError(422, "UNPROCESSABLE_REQUEST", unknownZone, "/end", "/zoneId")
        assertError(400, "VALIDATION_FAILED", put(session, path, hours("24:00", "7:00")), "/start", "/end")
        assertEquals(kept, settings())

        repeat(2) { assertEquals(204, delete(session, path).statusCode()) }
        assertTrue(settings()["quietHours"].isNull)
    }

    /** P3-11 */
    @Test
    fun `a device is registered once and its secrets are not returned`() {
        val (device, endpoint) = TestDevice.random() to endpoint()
        val first = register(session, endpoint, device).ok("PushSubscription")
        val renewed = TestDevice.random()
        val second = register(session, endpoint, renewed, "User-Agent", "Phone 2").ok("PushSubscription")
        assertEquals(first["subscriptionId"], second["subscriptionId"], "키만 바꾼다")
        assertEquals("Phone 2", second["userAgent"].asString())

        val response = get(session, DEVICES)
        val list = response.ok("PushSubscriptionList")
        assertEquals(vapid.publicKey, list["applicationServerKey"].asString())
        assertEquals(listOf(second), list["items"].values().toList())
        assertEquals(false, second["stale"].asBoolean())
        listOf(endpoint, endpoint.substringAfterLast('/'), renewed.p256dh, renewed.auth).forEach {
            assertTrue(it !in response.body())
        }
        val stored = jdbc.sql("SELECT p256dh || ' ' || auth FROM push_subscriptions WHERE user_id = ?").param(member.id)
        assertEquals("${renewed.p256dh} ${renewed.auth}", stored.query(String::class.java).single())
        assertAudited(first["subscriptionId"].asString(), member, "PUSH_SUBSCRIPTION_REGISTERED")
    }

    @Test
    fun `simultaneous registrations of one device make one row`() {
        val (device, endpoint) = TestDevice.random() to endpoint()
        val ids = concurrently(4) { register(session, endpoint, device).ok("PushSubscription")["subscriptionId"].asString() }
        assertEquals(1, ids.toSet().size)
        assertAudited(ids.first(), member, "PUSH_SUBSCRIPTION_REGISTERED")
    }

    /** 한 기기를 나눠 쓰면 마지막에 등록한 사용자만 받는다. */
    @Test
    fun `a device moves to the user who registers it last`() {
        val (device, endpoint) = TestDevice.random() to endpoint()
        val before = register(session, endpoint, device).ok("PushSubscription")["subscriptionId"].asString()
        notify(contentReady(channel))
        assertEquals(1, jdbc.count("push_deliveries"))

        val next = jdbc.addUser(passwords)
        val nextSession = next.openSession(port)
        val after = register(nextSession, endpoint, device).ok("PushSubscription")["subscriptionId"].asString()
        assertNotEquals(before, after)
        assertEquals(0, jdbc.count("push_deliveries"), "앞 사용자에게 갈 푸시가 이 기기로 나가지 않는다")
        assertEquals(0, get(session, DEVICES).ok("PushSubscriptionList")["items"].size())
        assertAudited(after, next, "PUSH_SUBSCRIPTION_REGISTERED")
        // 앞 사용자는 같은 구독 ID 의 등록 기록으로 찾는다
        assertAudited(before, member, "PUSH_SUBSCRIPTION_REGISTERED")
        assertAudited(before, next, "PUSH_SUBSCRIPTION_REMOVED")
        assertError(404, "RESOURCE_NOT_FOUND", delete(session, "$DEVICES/$after"))
    }

    @Test
    fun `the eleventh device is refused but known ones are renewed`() {
        val endpoints = List(10) { endpoint() }
        endpoints.forEach { register(session, it).ok("PushSubscription") }
        assertError(422, "UNPROCESSABLE_REQUEST", register(session, endpoint()), "/endpoint")
        register(session, endpoints.first()).ok("PushSubscription")
        assertEquals(10, jdbc.count("push_subscriptions WHERE user_id = ?", member.id))
    }

    @Test
    fun `simultaneous registrations stop at ten devices`() {
        repeat(8) { register(session, endpoint()).ok("PushSubscription") }
        val responses = concurrently(6) { register(session, endpoint()) }
        assertEquals(mapOf(200 to 2, 422 to 4), responses.groupingBy { it.statusCode() }.eachCount())
        assertEquals(10, jdbc.count("push_subscriptions WHERE user_id = ?", member.id))
    }

    @Test
    fun `a device is removed by its owner once`() {
        val id = register(session, endpoint()).ok("PushSubscription")["subscriptionId"].asString()
        val other = jdbc.addUser(passwords, admin = true).openSession(port)
        assertError(404, "RESOURCE_NOT_FOUND", delete(other, "$DEVICES/$id"))
        assertEquals(204, delete(session, "$DEVICES/$id").statusCode())
        assertError(404, "RESOURCE_NOT_FOUND", delete(session, "$DEVICES/$id"))
        assertAudited(id, member, "PUSH_SUBSCRIPTION_REGISTERED", "PUSH_SUBSCRIPTION_REMOVED")
    }

    /** 서버 키를 바꾸거나 비우고 재시작한 서버. */
    @ParameterizedTest
    @ValueSource(strings = ["바꿈", "비움"])
    fun `a new server key makes old devices stale`(case: String) {
        register(session, endpoint()).ok("PushSubscription")
        val key = if (case == "바꿈") TestVapid().publicKey else ""
        startApi("PUSH_VAPID_PUBLIC_KEY=$key") { restarted ->
            val subscriptions = restarted.getBean(PushSubscriptions::class.java)
            assertEquals(key.ifEmpty { null }, subscriptions.serverKey)
            assertEquals(key.isNotEmpty(), subscriptions.list(actor()).single().stale)
            // 화면이 옛 키로 구독한 기기를 등록하려 한다
            val device = TestDevice.random()
            val request = SubscriptionRequest(endpoint(), device.p256dh, device.auth, vapid.publicKey, null)
            val failure = assertThrows(UnprocessableRequestException::class.java) {
                subscriptions.register(actor(), request, "trace")
            }
            assertEquals(setOf("applicationServerKey"), failure.reasons.keys)
        }
    }

    @ParameterizedTest
    @CsvSource(
        "PUT, $INBOX/{id}/read", "PUT, $SETTINGS/muted-kinds/PUBLISHED", "DELETE, $SETTINGS/muted-kinds/PUBLISHED",
        "PUT, $SETTINGS/quiet-hours", "DELETE, $SETTINGS/quiet-hours",
    )
    fun `changes need the csrf token`(method: String, path: String) {
        val id = notify(contentReady(channel))
        val body = hours("23:00", "07:00")
        val response = request(port, method, path.replace("{id}", "$id"), "Cookie", session.cookie, body = body)
        assertError(403, "CSRF_TOKEN_INVALID", response)
        listOf("notification_reads", "notification_mutes", "notification_quiet_hours").forEach {
            assertEquals(0, jdbc.count(it), it)
        }
    }

    private fun notify(request: NotificationRequest): UUID {
        transaction.execute { assertTrue(intake.accept(request)) }
        return jdbc.notificationId(request.eventId)
    }

    private fun assertHidden(session: TestSession, id: UUID) {
        val (hidden, missing) = listOf(id, UUID.randomUUID()).map { markRead(session, it) }
        assertError(404, "RESOURCE_NOT_FOUND", hidden)
        assertEquals(errorWithoutTraceId(missing), errorWithoutTraceId(hidden))
    }

    private fun assertAudited(subscription: String, actor: TestUser, vararg actions: String) {
        val rows = jdbc.sql(
            """
            SELECT action FROM audit_log
            WHERE entity_type = 'PUSH_SUBSCRIPTION' AND entity_id = ? AND actor_id = ? AND channel_id IS NULL
            ORDER BY created_at
            """,
        ).params(UUID.fromString(subscription), actor.id).query(String::class.java).list()
        assertEquals(actions.toList(), rows)
    }

    private fun page(session: TestSession, query: String) = get(session, "$INBOX?$query").ok("NotificationPage")

    private fun inbox(session: TestSession): List<JsonNode> = page(session, "limit=100")["items"].values().toList()

    private fun markRead(session: TestSession, id: UUID) = put(session, "$INBOX/$id/read")

    private fun settings(): JsonNode = get(session, SETTINGS).ok("NotificationSettings")

    private fun mutedKinds() = settings()["mutedKinds"].values().map { it.asString() }

    private fun hours(start: String, end: String, zoneId: String = "Asia/Seoul"): String =
        Contracts.json.writeValueAsString(mapOf("start" to start, "end" to end, "zoneId" to zoneId))

    private fun endpoint() = "https://fcm.googleapis.com/fcm/send/${UUID.randomUUID()}"

    private fun register(
        session: TestSession,
        endpoint: String,
        device: TestDevice = TestDevice.random(),
        vararg headers: String,
    ): HttpResponse<String> = request(
        port, "PUT", DEVICES, *session.headers, *headers,
        body = Contracts.json.writeValueAsString(
            mapOf(
                "endpoint" to endpoint, "p256dh" to device.p256dh, "auth" to device.auth,
                "applicationServerKey" to vapid.publicKey,
            ),
        ),
    )

    private fun actor() = Actor(member.id, member.loginId, admin = false)

    private fun get(session: TestSession, path: String) = request(port, "GET", path, *session.headers)

    private fun put(session: TestSession, path: String, body: String? = null) =
        request(port, "PUT", path, *session.headers, body = body)

    private fun delete(session: TestSession, path: String) = request(port, "DELETE", path, *session.headers)

    private fun HttpResponse<String>.ok(schema: String): JsonNode {
        assertEquals(200, statusCode(), body())
        val tree = Contracts.json.readTree(body())
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema(schema), tree))
        return tree
    }

    companion object {
        private val vapid = TestVapid()

        @JvmStatic
        @DynamicPropertySource
        fun push(registry: DynamicPropertyRegistry) = registry.add("PUSH_VAPID_PUBLIC_KEY") { vapid.publicKey }
    }
}
