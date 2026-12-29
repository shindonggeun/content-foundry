package foundry.domainlayer.auth.application.service

import foundry.domainlayer.auth.application.port.out.MfaStore
import foundry.domainlayer.auth.application.port.out.PasswordHasher
import foundry.domainlayer.auth.application.port.out.ThrottleScope
import foundry.domainlayer.auth.application.port.out.ThrottleStore
import foundry.support.Contracts
import foundry.support.PostgresApiTest
import foundry.support.TestPostgres
import foundry.support.TestSession
import foundry.support.TestUser
import foundry.support.addUser
import foundry.support.after
import foundry.support.assertError
import foundry.support.concurrently
import foundry.support.confirmTotp
import foundry.support.count
import foundry.support.decodeBase32
import foundry.support.freshTotpCode
import foundry.support.postAuth
import foundry.support.randomMfaKey
import foundry.support.recoveryCodes
import foundry.support.request
import foundry.support.startTotp
import foundry.support.verifyMfa
import foundry.support.whileFailing
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.IllegalTransactionStateException
import org.springframework.transaction.support.TransactionOperations
import java.net.http.HttpResponse
import java.sql.Connection
import java.time.Duration
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** P1-26: 같은 코드는 동시에 보내도 한 번만 통하고, 도중에 실패하면 아무것도 바뀌지 않으며, DB 에 원문이 없다. */
@PostgresApiTest
class MfaPostgresTest @Autowired constructor(
    @param:LocalServerPort private val port: Int,
    private val jdbc: JdbcClient,
    private val passwords: PasswordHasher,
    private val auth: AuthService,
    private val recentMfa: RecentMfa,
    private val mfaStore: MfaStore,
    private val throttleStore: ThrottleStore,
    private val tx: TransactionOperations,
) {
    private val user = jdbc.addUser(passwords)
    /** TOTP 를 켜면 새 쿠키로 바뀐다. */
    private var session = user.openSession(port)

    /** [session] 으로 TOTP 를 켠 뒤의 비밀값과 복구 코드. */
    private class Enrollment(val secret: String, val codes: List<String>)

    @Test
    fun `work begins only after the code is verified`() {
        val secret = enroll().secret
        val pending = user.openSession(port)
        assertError(401, "MFA_REQUIRED", request(port, "GET", "/api/v1/channels", *pending.headers))
        val verified = pending.after(verifyMfa(port, pending, jdbc.freshTotpCode(user, secret)))
        assertEquals(200, request(port, "GET", "/api/v1/channels", *verified.headers).statusCode())
        assertRefused(pending)
        val length = "SELECT expires_at = created_at + INTERVAL '12 hours' FROM user_sessions WHERE user_id = ? AND id = ?"
        assertEquals(true, jdbc.sql(length).params(user.id, verified.id()).query(Boolean::class.java).single())
    }

    @Test
    fun `one totp code opens one session`() {
        val secret = enroll().secret
        val pending = List(8) { user.openSession(port) }
        val code = jdbc.freshTotpCode(user, secret)
        assertOneAccepted(concurrently(8) { verifyMfa(port, pending[it], code) })
    }

    @Test
    fun `one recovery code opens one session`() {
        val code = enroll().codes.first()
        val pending = List(8) { user.openSession(port) }
        assertOneAccepted(concurrently(8) { verifyMfa(port, pending[it], code) })
        assertEquals(1, jdbc.count("mfa_recovery_codes WHERE user_id = ? AND used_at IS NOT NULL", user.id))
        assertEquals(1, audits("MFA_RECOVERY_CODE_USED"))
    }

    @Test
    fun `confirming twice at once gives one set of recovery codes`() {
        val code = jdbc.freshTotpCode(user, user.startTotp(port, session))
        val responses = concurrently(2) { confirmTotp(port, session, code) }
        assertEquals(listOf(200, 409), responses.map { it.statusCode() }.sorted())
        assertEquals(10, jdbc.count("mfa_recovery_codes WHERE user_id = ?", user.id))
        assertEquals(1, audits("MFA_ENABLED"))
        val confirmed = responses.single { it.statusCode() == 200 }
        val verified = session.after(confirmed, "/session")
        assertEquals(200, verifyMfa(port, verified, recoveryCodes(confirmed).first()).statusCode())
    }

    /** 잠금을 기다린 뒤에 다시 읽지 않으면, 앞의 비밀값으로 확인하고 확인하지 않은 비밀값을 켜게 된다. */
    @Test
    fun `a secret replaced while waiting is not turned on`() {
        user.startTotp(port, session)
        val first = storedSecret()
        val code = jdbc.freshTotpCode(user, user.startTotp(port, session))
        val replace = "UPDATE user_mfa SET secret_ciphertext = decode('$first', 'hex') WHERE user_id = ?"
        assertError(422, "UNPROCESSABLE_REQUEST", afterWaiting(replace) { confirmTotp(port, session, code) }, "/code")
        assertEquals(1, jdbc.count("user_mfa WHERE user_id = ? AND enabled_at IS NULL", user.id))
    }

    @Test
    fun `a code used while waiting is refused`() {
        val code = jdbc.freshTotpCode(user, enroll().secret)
        val use = "UPDATE user_mfa SET last_used_step = EXTRACT(EPOCH FROM now())::bigint / 30 + 1 WHERE user_id = ?"
        assertError(422, "UNPROCESSABLE_REQUEST", afterWaiting(use) { verifyMfa(port, session, code) }, "/code")
    }

    @Test
    fun `an enrollment started while another is confirmed does not replace the secret`() {
        user.startTotp(port, session)
        val before = storedSecret()
        val response = afterWaiting("UPDATE user_mfa SET enabled_at = now() WHERE user_id = ?") {
            postAuth(port, session, "mfa/totp", "password", user.password)
        }
        assertError(409, "MFA_STATE_CONFLICT", response)
        assertEquals(before, storedSecret())
    }

    @Test
    fun `a session ended while waiting cannot start enrollment`() {
        val revoke = "UPDATE user_sessions SET revoked_at = now() WHERE user_id = ?"
        val response = afterWaiting(revoke) {
            postAuth(port, session, "mfa/totp", "password", user.password)
        }
        assertError(401, "AUTHENTICATION_REQUIRED", response)
        assertEquals(0, jdbc.count("user_mfa WHERE user_id = ?", user.id))
    }

    @Test
    fun `a session ended while waiting does not use up the code`() {
        val enrollment = enroll()
        val revoke = "UPDATE user_sessions SET revoked_at = now() WHERE user_id = ?"
        val response = afterWaiting(revoke) { verifyMfa(port, session, enrollment.codes.first()) }
        assertError(401, "AUTHENTICATION_REQUIRED", response)
        assertEquals(0, jdbc.count("mfa_recovery_codes WHERE user_id = ? AND used_at IS NOT NULL", user.id))
        assertEquals(0, audits("MFA_RECOVERY_CODE_USED"))
    }

    @Test
    fun `a session ended while waiting cannot turn the second step off`() {
        val enrollment = enroll()
        val ended = session
        val survivor = user.openSession(port)
        val response = afterWaiting("UPDATE user_sessions SET revoked_at = now() WHERE user_id = ? AND id = '${ended.id()}'") {
            postAuth(port, ended, "mfa/totp/disable", "code", enrollment.codes.first())
        }
        assertError(401, "AUTHENTICATION_REQUIRED", response)
        assertEquals(1, jdbc.count("user_mfa WHERE user_id = ? AND enabled_at IS NOT NULL", user.id))
        assertEquals(200, verifyMfa(port, survivor, enrollment.codes.first()).statusCode())
    }

    /** 다른 탭의 확인이 토큰을 바꾸기 직전에 로그아웃을 누른 경우. */
    @Test
    fun `logout ends the session even when its token changes meanwhile`() {
        val enrollment = enroll()
        val before = auth.findSession(session.cookie.substringAfter('='))!!
        val renewed = session.after(verifyMfa(port, session, enrollment.codes.first()))
        auth.logout(before)
        assertRefused(renewed)
    }

    @Test
    fun `failed audit leaves enrollment pending and other sessions open`() {
        val other = user.openSession(port)
        val code = jdbc.freshTotpCode(user, user.startTotp(port, session))
        jdbc.whileFailing("INSERT", "audit_log", "NEW.actor_id = '${user.id}'") {
            assertError(500, "INTERNAL_ERROR", confirmTotp(port, session, code))
        }
        assertEquals(1, jdbc.count("user_mfa WHERE user_id = ? AND enabled_at IS NULL AND last_used_step = 0", user.id))
        assertEquals(0, jdbc.count("mfa_recovery_codes WHERE user_id = ?", user.id))
        val untouched = "user_sessions WHERE user_id = ? AND revoked_at IS NULL AND mfa_verified_at IS NULL"
        assertEquals(2, jdbc.count(untouched, user.id))

        assertEquals(200, confirmTotp(port, session, code).statusCode(), "같은 코드로 다시 할 수 있다")
        assertRefused(other)
    }

    @Test
    fun `disabling removes everything and ends other sessions`() {
        val enrollment = enroll()
        val other = user.openSession(port)
        val response = postAuth(port, session, "mfa/totp/disable", "code", enrollment.codes.first())
        assertEquals(200, response.statusCode(), response.body())
        assertRefused(other)
        listOf("user_mfa", "mfa_recovery_codes", "user_sessions WHERE mfa_verified_at IS NOT NULL AND revoked_at IS NULL")
            .map { if ("WHERE" in it) "$it AND" else "$it WHERE" }
            .forEach { assertEquals(0, jdbc.count("$it user_id = ?", user.id), it) }
        assertEquals(1, audits("MFA_DISABLED"))
        assertEquals(200, request(port, "GET", "/api/v1/channels", *session.headers).statusCode())
    }

    @Test
    fun `enrollment must be confirmed within ten minutes`() {
        val secret = user.startTotp(port, session)
        jdbc.sql("UPDATE user_mfa SET updated_at = now() - INTERVAL '10 minutes' WHERE user_id = ?").param(user.id).update()
        assertError(409, "MFA_STATE_CONFLICT", confirmTotp(port, session, jdbc.freshTotpCode(user, secret)))
    }

    @Test
    fun `recent authentication follows the session, the user and the time`() {
        val id = session.id()
        assertThrows(RecentMfaRequiredException::class.java) { recentMfa.require(id) }
        enroll()
        tx.executeWithoutResult { recentMfa.require(id) }
        listOf(
            "UPDATE user_sessions SET mfa_verified_at = now() - INTERVAL '10 minutes' WHERE user_id = ?" to
                "UPDATE user_sessions SET mfa_verified_at = now() WHERE user_id = ?",
            "UPDATE users SET enabled = FALSE WHERE id = ?" to "UPDATE users SET enabled = TRUE WHERE id = ?",
            "UPDATE user_mfa SET enabled_at = NULL WHERE user_id = ?" to
                "UPDATE user_mfa SET enabled_at = now() WHERE user_id = ?",
            "UPDATE user_sessions SET revoked_at = now() WHERE user_id = ?" to
                "UPDATE user_sessions SET revoked_at = NULL WHERE user_id = ?",
        ).forEach { (change, undo) ->
            jdbc.sql(change).param(user.id).update()
            assertThrows(RecentMfaRequiredException::class.java, { recentMfa.require(id) }, change)
            jdbc.sql(undo).param(user.id).update()
            recentMfa.require(id)
        }
    }

    @Test
    fun `password change requires recent verification and preserves its timestamp`() {
        val enrollment = enroll()
        val pending = user.openSession(port)
        val proposed = UUID.randomUUID().toString()
        fun change(current: TestSession) = request(
            port, "PUT", "/api/v1/auth/password", *current.headers,
            body = Contracts.json.writeValueAsString(mapOf("currentPassword" to user.password, "newPassword" to proposed)),
        )

        assertError(401, "MFA_REQUIRED", change(pending))
        jdbc.sql("UPDATE user_sessions SET mfa_verified_at = now() - INTERVAL '10 minutes' WHERE id = ?")
            .param(session.id()).update()
        assertError(403, "RECENT_MFA_REQUIRED", change(session))
        val verification = verifyMfa(port, session, enrollment.codes.first())
        val freshlyVerified = session.after(verification)
        val changed = change(freshlyVerified)
        assertEquals(200, changed.statusCode(), changed.body())
        val mfa = "/mfa/verifiedAt"
        assertEquals(Contracts.json.readTree(verification.body()).at(mfa), Contracts.json.readTree(changed.body()).at(mfa))
        assertRefused(pending)
        assertRefused(freshlyVerified)
    }

    /** 키를 잃었을 때의 복구 절차(recovery-runbook). */
    @Test
    fun `recovery codes work without the encryption key`() {
        val enrollment = enroll()
        jdbc.sql("UPDATE user_mfa SET key_id = '0000000000000000' WHERE user_id = ?").param(user.id).update()
        assertError(500, "INTERNAL_ERROR", verifyMfa(port, session, jdbc.freshTotpCode(user, enrollment.secret)))
        val verified = session.after(verifyMfa(port, session, enrollment.codes[0]))
        assertEquals(200, postAuth(port, verified, "mfa/totp/disable", "code", enrollment.codes[1]).statusCode())
    }

    @Test
    fun `failed audit keeps the session that was being ended`() {
        val other = user.openSession(port)
        val otherId = other.id()
        jdbc.whileFailing("INSERT", "audit_log", "NEW.actor_id = '${user.id}'") {
            assertError(500, "INTERNAL_ERROR", end(otherId))
        }
        assertEquals(otherId, other.id())
    }

    @Test
    fun `only the latest fifty sessions are listed`() {
        jdbc.sql(
            """
            INSERT INTO user_sessions (id, user_id, token_hash, created_at, expires_at)
            SELECT gen_random_uuid(), ?, md5(n || ?) || md5(?), now() - n * INTERVAL '1 minute', now() + INTERVAL '1 hour'
            FROM generate_series(1, 50) n
            """,
        ).params(user.id, user.loginId, user.loginId).update()
        val list = request(port, "GET", "/api/v1/auth/sessions", *session.headers)
        val items = Contracts.json.readTree(list.body())["items"].values()
        assertEquals(50, items.size)
        assertEquals(true, items.first()["current"].asBoolean())
    }

    @Test
    fun `only live sessions of the user are listed and ended`() {
        val (ended, expired) = List(2) { user.openSession(port) }
        val stranger = jdbc.addUser(passwords).openSession(port)
        val expiredId = expired.id()
        assertEquals(204, end(ended.id()).statusCode())
        jdbc.sql("UPDATE user_sessions SET created_at = now() - INTERVAL '2 hours', expires_at = now() WHERE id = ?")
            .param(expiredId).update()
        assertRefused(ended)
        listOf(expiredId, stranger.id()).forEach { assertError(404, "RESOURCE_NOT_FOUND", end(it)) }
        assertEquals(1, audits("SESSION_REVOKED"))
        val list = request(port, "GET", "/api/v1/auth/sessions", *session.headers)
        val item = Contracts.json.readTree(list.body())["items"].values().single()
        assertEquals("127.0.0.1", item["clientAddress"].asString())
        assertEquals(true, item["current"].asBoolean())
    }

    @Test
    @ExtendWith(OutputCaptureExtension::class)
    fun `neither the database nor the log holds a secret`(output: CapturedOutput) {
        val enrollment = enroll()
        val pending = user.openSession(port)
        assertError(422, "UNPROCESSABLE_REQUEST", verifyMfa(port, pending, "a".repeat(16)), "/code")
        val code = jdbc.freshTotpCode(user, enrollment.secret)
        val verified = pending.after(verifyMfa(port, pending, code))
        val replaced = recoveryCodes(postAuth(port, verified, "mfa/recovery-codes", "code", enrollment.codes.first()))
        assertEquals(200, verifyMfa(port, verified, replaced.first()).statusCode())

        val rows = mapOf(
            "audit_log" to "actor_id", "user_mfa" to "user_id", "mfa_recovery_codes" to "user_id",
            "user_sessions" to "user_id",
        ).flatMap { (table, column) ->
            jdbc.sql("SELECT t::text FROM $table t WHERE $column = ?").param(user.id).query(String::class.java).list()
                .also { assertEquals(true, it.isNotEmpty(), table) }
        }.joinToString("\n")
        val codes = enrollment.codes + replaced
        val secrets = codes + codes.map { it.replace("-", "") } + listOf(
            enrollment.secret, HexFormat.of().formatHex(decodeBase32(enrollment.secret)), user.password,
            verified.csrfToken, verified.cookie.substringAfter('='),
        )
        assertEquals(emptyList<String>(), secrets.filter { it in rows })
        // 6자리는 UUID 나 시각과 우연히 겹칠 수 있어 로그에서 앞뒤에 글자가 없는 것만 찾는다
        assertEquals(emptyList<String>(), secrets.filter { it in output.all })
        assertEquals(false, Regex("(?<![0-9A-Za-z.-])$code(?![0-9A-Za-z.-])").containsMatchIn(output.all))
    }

    /** 시도 기록이 업무 롤백에 휩쓸리거나, 잠금 없이 상태를 읽는 실수를 바로 드러낸다. */
    @Test
    fun `stores refuse the wrong transaction boundary`() {
        assertThrows(IllegalTransactionStateException::class.java) { mfaStore.lock(user.id) }
        assertThrows(IllegalTransactionStateException::class.java) {
            tx.executeWithoutResult { throttleStore.reset(ThrottleScope.MFA, "0".repeat(64)) }
        }
    }

    private fun enroll(): Enrollment {
        val secret = user.startTotp(port, session)
        val confirmed = confirmTotp(port, session, jdbc.freshTotpCode(user, secret))
        session = session.after(confirmed, "/session")
        return Enrollment(secret, recoveryCodes(confirmed))
    }

    private fun storedSecret(): String =
        jdbc.sql("SELECT encode(secret_ciphertext, 'hex') FROM user_mfa WHERE user_id = ?").param(user.id)
            .query(String::class.java).single()

    /** 사용자 행을 잠근 채 요청을 보내고, 그 요청이 기다리기 시작하면 [change] 를 커밋한다. */
    private fun afterWaiting(change: String, send: () -> HttpResponse<String>): HttpResponse<String> =
        TestPostgres.connect().use { holder ->
            holder.autoCommit = false
            holder.run("SELECT id FROM users WHERE id = ? FOR NO KEY UPDATE")
            val response = CompletableFuture.supplyAsync(send)
            await().atMost(Duration.ofSeconds(9)).until { holder.blocksAnother() }
            holder.run(change)
            holder.commit()
            response.get(20, TimeUnit.SECONDS)
        }

    private fun Connection.run(sql: String) {
        prepareStatement(sql).use { it.setObject(1, user.id); it.execute() }
    }

    private fun Connection.blocksAnother(): Boolean = createStatement().use { statement ->
        val sql = "SELECT count(*) FROM pg_locks WHERE NOT granted AND pg_backend_pid() = ANY (pg_blocking_pids(pid))"
        statement.executeQuery(sql).use { it.next() && it.getInt(1) > 0 }
    }

    /** 나머지는 이미 쓴 코드이거나, 시도 제한에 걸린다. */
    private fun assertOneAccepted(responses: List<HttpResponse<String>>) {
        assertEquals(1, responses.count { it.statusCode() == 200 })
        assertEquals(emptySet<Int>(), responses.map { it.statusCode() }.toSet() - setOf(200, 422, 429))
        val opened = "user_sessions WHERE user_id = ? AND mfa_verified_at IS NOT NULL AND id <> ?"
        assertEquals(1, jdbc.count(opened, user.id, session.id()))
    }

    private fun audits(action: String) =
        jdbc.count("audit_log WHERE actor_id = ? AND action = ? AND channel_id IS NULL", user.id, action)

    private fun end(id: UUID) = request(port, "DELETE", "/api/v1/auth/sessions/$id", *session.headers)

    private fun TestSession.id(): UUID =
        Contracts.json.readTree(request(port, "GET", "/api/v1/auth/sessions", *headers).body())["items"].values()
            .single { it["current"].asBoolean() }["sessionId"].asString().let(UUID::fromString)

    private fun assertRefused(session: TestSession) =
        assertError(401, "AUTHENTICATION_REQUIRED", request(port, "GET", "/api/v1/auth/session", *session.headers))

    private companion object {
        val KEY = randomMfaKey()

        @JvmStatic
        @DynamicPropertySource
        fun mfaKey(registry: DynamicPropertyRegistry) = registry.add("AUTH_MFA_ENCRYPTION_KEY") { KEY }
    }
}
