package foundry

import foundry.application.auth.PasswordHasher
import foundry.application.idempotency.requestHash
import foundry.support.Contracts
import foundry.support.PostgresApiTest
import foundry.support.TestPostgres
import foundry.support.TestSession
import foundry.support.TestUser
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.count
import foundry.support.createChannel
import foundry.support.randomKey
import foundry.support.randomSlug
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.AbstractPlatformTransactionManager
import java.net.http.HttpResponse
import java.sql.Connection
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** P1-12: 같은 키의 요청은 몇 번, 언제 와도 한 번만 커밋된다. */
@PostgresApiTest
class IdempotencyPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val transactions: AbstractPlatformTransactionManager,
) {
    private lateinit var admin: TestUser
    private lateinit var session: TestSession
    private val key = randomKey()
    private val slug = randomSlug()

    @BeforeEach
    fun login() {
        admin = jdbc.addUser(passwords, admin = true)
        session = admin.openSession(port)
    }

    @Test
    fun `same key and input returns the first response`() {
        val first = create()
        assertEquals(201, first.statusCode(), first.body())
        val body = Contracts.json.readTree(first.body())
        assertEquals(emptySet<String>(), Contracts.violations(Contracts.openApiSchema("Channel"), body))
        assertEquals(slug, body["slug"].asString())

        val again = create()
        assertEquals(201, again.statusCode())
        assertEquals(first.body(), again.body())
        assertEquals(first.headers().firstValue("Content-Type"), again.headers().firstValue("Content-Type"))
        assertCommitted(channels = 1)
    }

    @Test
    fun `same key with another input is a conflict`() {
        assertEquals(201, create().statusCode())
        val other = randomSlug()
        assertError(409, "IDEMPOTENCY_CONFLICT", create(slug = other))
        assertEquals(0, jdbc.count("channels WHERE slug = ?", other))
        assertCommitted(channels = 1)
    }

    @Test
    fun `keys are counted per caller`() {
        assertEquals(201, create().statusCode())
        val other = jdbc.addUser(passwords, admin = true).openSession(port)
        val response = createChannel(port, other, key)
        assertEquals(201, response.statusCode(), response.body())
    }

    @Test
    fun `concurrent requests with one key commit once`() {
        // 연결 풀(4)보다 많이 보낸다. 첫 요청은 연결 하나로 끝나므로 기다리는 요청이 풀을 채워도 멈추지 않는다
        val responses = concurrently(8) { create() }
        assertEquals(setOf(201), responses.map { it.statusCode() }.toSet(), responses.map { it.body() }.toString())
        assertEquals(1, responses.map { it.body() }.toSet().size)
        assertCommitted(channels = 1)
    }

    @Test
    fun `concurrent requests with one key and different inputs commit one of them`() {
        val slugs = listOf(slug, randomSlug())
        val responses = concurrently(2) { create(slug = slugs[it]) }
        assertEquals(listOf(201, 409), responses.map { it.statusCode() }.sorted())
        assertError(409, "IDEMPOTENCY_CONFLICT", responses.single { it.statusCode() == 409 })
        assertEquals(1, jdbc.count("channels WHERE slug IN (?, ?)", *slugs.toTypedArray()))
        assertEquals(1, jdbc.count("idempotent_requests WHERE actor_id = ?", admin.id))
    }

    @Test
    fun `different keys cannot create one slug twice`() {
        val responses = concurrently(2) { createChannel(port, session, randomKey(), slug) }
        assertEquals(listOf(201, 422), responses.map { it.statusCode() }.sorted())
        assertError(422, "UNPROCESSABLE_REQUEST", responses.single { it.statusCode() == 422 }, "/slug")
        assertCommitted(channels = 1)
    }

    /** 순서를 고정한다: 다른 트랜잭션이 같은 키를 쓰는 동안 기다렸다가 그 결과를 따른다. */
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `request waits for the transaction that holds the key`(commits: Boolean) {
        val stored = """{"stored":true}"""
        TestPostgres.connect().use { holder ->
            holder.autoCommit = false
            holder.insertRequest(stored)
            val response = CompletableFuture.supplyAsync { create() }
            await().atMost(Duration.ofSeconds(20)).until { holder.blocksAnother() }
            assertFalse(response.isDone)

            if (commits) holder.commit() else holder.rollback()
            val result = response.get(20, TimeUnit.SECONDS)
            assertEquals(201, result.statusCode(), result.body())
            if (commits) assertEquals(stored, result.body()) else assertNotEquals(stored, result.body())
        }
        assertCommitted(channels = if (commits) 0 else 1)
    }

    /** 기다리는 요청이 연결 풀을 계속 잡고 있지 않는다. */
    @Test
    fun `waiting request gives up after the transaction timeout`() {
        assertEquals(10, transactions.defaultTimeout, "application.yml 의 spring.transaction.default-timeout")
        TestPostgres.connect().use { holder ->
            holder.autoCommit = false
            holder.insertRequest("""{"stored":true}""")
            transactions.defaultTimeout = 1
            try {
                assertError(500, "INTERNAL_ERROR", create())
            } finally {
                transactions.defaultTimeout = 10
            }
            holder.rollback()
        }
        assertNothingCommitted()
        assertEquals(201, create().statusCode())
        assertCommitted(channels = 1)
    }

    /** 채널과 멤버를 쓴 뒤 감사 기록만 실패시킨다. 트리거는 이 테스트의 관리자에게만 걸린다. */
    @Test
    fun `failure after the channel insert rolls everything back`() {
        val name = "fail_audit_${UUID.randomUUID().toString().replace("-", "")}"
        jdbc.sql(
            """
            CREATE FUNCTION $name() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                IF NEW.actor_id = '${admin.id}'
                    AND EXISTS (SELECT 1 FROM channel_members WHERE channel_id = NEW.channel_id) THEN
                    RAISE EXCEPTION 'audit failure for test';
                END IF;
                RETURN NEW;
            END;
            $$
            """,
        ).update()
        try {
            jdbc.sql("CREATE TRIGGER $name BEFORE INSERT ON audit_log FOR EACH ROW EXECUTE FUNCTION $name()").update()
            assertError(500, "INTERNAL_ERROR", create())
            assertNothingCommitted()
        } finally {
            // 함수를 지우면 트리거도 함께 지워진다
            jdbc.sql("DROP FUNCTION $name() CASCADE").update()
        }
        assertEquals(201, create().statusCode())
        assertCommitted(channels = 1)
    }

    @Test
    fun `failed request leaves nothing and its key can be reused`() {
        val response = createChannel(port, session, key, slug, locale = "xx-XX", zoneId = "Asia/Nowhere")
        assertError(422, "UNPROCESSABLE_REQUEST", response, "/locale", "/zoneId")
        assertNothingCommitted()
        assertEquals(201, create().statusCode())
        assertCommitted(channels = 1)
    }

    @Test
    fun `permission is checked before the stored response`() {
        assertEquals(201, create().statusCode())
        jdbc.sql("UPDATE users SET is_admin = FALSE WHERE id = ?").param(admin.id).update()
        assertError(403, "CHANNEL_ACCESS_DENIED", create())
    }

    private fun create(slug: String = this.slug) = createChannel(port, session, key, slug)

    private fun assertNothingCommitted() = assertCommitted(channels = 0, requests = 0)

    /** 이 테스트의 관리자가 남긴 행. */
    private fun assertCommitted(channels: Int, requests: Int = 1) {
        assertEquals(channels, jdbc.count("channels WHERE slug = ?", slug))
        assertEquals(channels, jdbc.count("channel_members WHERE user_id = ? AND role = 'OWNER'", admin.id))
        assertEquals(channels, jdbc.count("audit_log WHERE actor_id = ? AND action = 'CHANNEL_CREATED'", admin.id))
        assertEquals(requests, jdbc.count("idempotent_requests WHERE actor_id = ?", admin.id))
    }

    private fun concurrently(count: Int, send: (Int) -> HttpResponse<String>): List<HttpResponse<String>> {
        val barrier = CyclicBarrier(count)
        return Executors.newFixedThreadPool(count).use { pool ->
            pool.invokeAll(List(count) { index -> Callable { barrier.await(); send(index) } }).map { it.get() }
        }
    }

    private fun Connection.insertRequest(body: String) {
        val fields = mapOf("slug" to slug, "locale" to "ko-KR", "zoneId" to "Asia/Seoul")
        val sql = """
            INSERT INTO idempotent_requests
                (id, actor_id, operation, idempotency_key, request_hash, response_status, response_body)
            VALUES (?, ?, 'createChannel', ?, ?, 201, ?)
        """
        prepareStatement(sql).use { statement ->
            val values = listOf(UUID.randomUUID(), admin.id, key, requestHash("POST", "/api/v1/channels", fields), body)
            values.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            assertEquals(1, statement.executeUpdate())
        }
    }

    /** 이 연결의 트랜잭션을 기다리는 다른 연결이 있는가. pg_stat_activity 는 트랜잭션 안에서 처음 읽은 값이 유지돼 쓰지 않는다. */
    private fun Connection.blocksAnother(): Boolean = createStatement().use { statement ->
        val sql = "SELECT count(*) FROM pg_locks WHERE NOT granted AND pg_backend_pid() = ANY (pg_blocking_pids(pid))"
        statement.executeQuery(sql).use { it.next() && it.getInt(1) > 0 }
    }
}
