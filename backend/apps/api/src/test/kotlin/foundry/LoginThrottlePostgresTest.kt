package foundry

import foundry.application.auth.AuthService
import foundry.application.auth.ClientInfo
import foundry.application.auth.PasswordHasher
import foundry.application.auth.ThrottleStore
import foundry.application.auth.TooManyAttemptsException
import foundry.application.stableHash
import foundry.support.PostgresApiTest
import foundry.support.TestUser
import foundry.support.addUser
import foundry.support.assertError
import foundry.support.concurrently
import foundry.support.count
import foundry.support.startApi
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import java.net.http.HttpResponse
import java.util.UUID
import kotlin.random.Random

/** P1-27: 로그인 시도 제한은 DB 에 남아 재시작과 동시 요청으로 풀리지 않는다. 테스트마다 다른 주소를 쓴다. */
@PostgresApiTest
@TestPropertySource(properties = ["AUTH_TRUSTED_PROXIES=127.0.0.1/32"])
class LoginThrottlePostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val store: ThrottleStore,
) {
    private val address = "10.${List(3) { Random.nextInt(256) }.joinToString(".")}"
    private val user = jdbc.addUser(passwords)
    private val account = stableHash("throttle-v1", "ACCOUNT", user.loginId)
    private val source = stableHash("throttle-v1", "ADDRESS", address)

    @Test
    fun `the block survives a restart and ends with time`() {
        repeat(5) { assertError(401, "AUTHENTICATION_REQUIRED", login("wrong")) }
        assertThrottled(login())
        // 기동하는 동안 풀리지 않게 마지막 단계인 15분까지 올린다
        jdbc.sql("UPDATE auth_throttles SET failures = 12, blocked_until = now() WHERE key_hash = ?").param(account).update()
        assertError(401, "AUTHENTICATION_REQUIRED", login("wrong"))
        startApi { context ->
            val blocked = assertThrows(TooManyAttemptsException::class.java) {
                context.getBean(AuthService::class.java).login(user.loginId, user.password, ClientInfo("192.0.2.1", null))
            }
            assertTrue(blocked.retryAfter.toMinutes() in 10..15, "${blocked.retryAfter}")
        }
        assertThrottled(login())
        unblock(account)
        assertEquals(200, login().statusCode())
    }

    @Test
    fun `only one of many simultaneous attempts is compared`() {
        attempts("ACCOUNT", account, failures = 5)
        val responses = concurrently(10) { login("wrong") }
        assertEquals(listOf(401) + List(9) { 429 }, responses.map { it.statusCode() }.sorted())
        assertEquals(6, failures(account), "막힌 요청은 세지 않는다")
        assertEquals(1, failures(source), "계정이 막혀 비교하지 않은 요청은 주소에도 남지 않는다")
    }

    /** 앞의 시도를 기다린 요청이 방금 적힌 시각 때문에 막힌 것으로 보이지 않는다. */
    @Test
    fun `simultaneous attempts within the free count are all compared and counted`() {
        repeat(5) {
            val other = jdbc.addUser(passwords)
            val responses = concurrently(4) { other.login(port, "wrong", "X-Forwarded-For", address) }
            assertEquals(List(4) { 401 }, responses.map { it.statusCode() })
            assertEquals(4, failures(stableHash("throttle-v1", "ACCOUNT", other.loginId)))
            jdbc.sql("DELETE FROM auth_throttles WHERE key_hash = ?").param(source).update()
        }
    }

    @Test
    fun `success forgets the account but not the address`() {
        repeat(3) { login("wrong") }
        assertEquals(200, login().statusCode())
        assertEquals(0, jdbc.count("auth_throttles WHERE key_hash = ?", account))
        assertEquals(3, failures(source))
    }

    @Test
    fun `an address is blocked across accounts whatever the client claims`() {
        attempts("ADDRESS", source, failures = 19)
        assertError(401, "AUTHENTICATION_REQUIRED", TestUser.random().login(port, headers = from("198.51.100.1, $address")))
        listOf("198.51.100.2, $address", address, "$address, 127.0.0.1").forEach {
            assertThrottled(user.login(port, headers = from(it)))
        }
        assertEquals(0, jdbc.count("auth_throttles WHERE key_hash = ?", account), "주소가 막히면 계정은 세지 않는다")
        assertEquals(200, user.login(port, headers = from("10.255.255.255, 192.0.2.${Random.nextInt(256)}")).statusCode())
    }

    @Test
    fun `counting starts over a day after the first attempt`() {
        attempts("ACCOUNT", account, failures = 12)
        jdbc.sql("UPDATE auth_throttles SET window_started_at = now() - INTERVAL '24 hours' WHERE key_hash = ?")
            .param(account).update()
        assertError(401, "AUTHENTICATION_REQUIRED", login("wrong"))
        assertEquals(1, failures(account))
        assertError(401, "AUTHENTICATION_REQUIRED", login("wrong"))
    }

    @Test
    fun `cleanup removes only finished windows`() {
        fun row(age: String, blocked: String) = stableHash(UUID.randomUUID().toString()).also {
            jdbc.sql(
                """
                INSERT INTO auth_throttles (scope, key_hash, failures, blocked_until, window_started_at)
                VALUES ('MFA', ?, 1, now() + INTERVAL '$blocked', now() - INTERVAL '$age')
                """,
            ).param(it).update()
        }
        val finished = row(age = "24 hours", blocked = "0")
        val kept = listOf(row(age = "23 hours", blocked = "0"), row(age = "24 hours", blocked = "10 minutes"))
        assertTrue(store.purge() >= 1)
        assertEquals(0, jdbc.count("auth_throttles WHERE key_hash = ?", finished))
        kept.forEach { assertEquals(1, jdbc.count("auth_throttles WHERE key_hash = ?", it)) }
    }

    private fun login(password: String = user.password) = user.login(port, password, *from(address))

    private fun from(forwarded: String) = arrayOf("X-Forwarded-For", forwarded)

    private fun attempts(scope: String, keyHash: String, failures: Int) =
        jdbc.sql("INSERT INTO auth_throttles (scope, key_hash, failures, blocked_until) VALUES (?, ?, ?, now())")
            .params(scope, keyHash, failures).update()

    private fun failures(keyHash: String) =
        jdbc.sql("SELECT failures FROM auth_throttles WHERE key_hash = ?").param(keyHash).query(Int::class.java).single()

    private fun unblock(keyHash: String) =
        jdbc.sql("UPDATE auth_throttles SET blocked_until = now() WHERE key_hash = ?").param(keyHash).update()

    private fun assertThrottled(response: HttpResponse<String>) {
        assertError(429, "TOO_MANY_ATTEMPTS", response)
        assertTrue(response.headers().firstValue("Retry-After").orElseThrow().toInt() in 1..900)
    }
}
