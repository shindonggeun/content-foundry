package foundry.domainlayer.connection.application.service

import foundry.domainlayer.connection.adapter.out.chatgpt.CredentialFile
import foundry.domainlayer.connection.adapter.out.chatgpt.OAuthClient
import foundry.domainlayer.connection.application.port.out.TokenFile
import foundry.domainlayer.connection.domain.model.ConnectionException
import foundry.domainlayer.connection.domain.model.ConnectionStatus
import foundry.domainlayer.connection.domain.model.UsePurpose
import foundry.support.ChatGptFixture
import foundry.support.FakeAuthServer
import foundry.support.FakeConnectionStore
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS

/** 서로 다른 JVM 이 같은 토큰 파일을 쓴다. */
class ChatGptRefreshProcessTest : ChatGptFixture() {
    private val received = CountDownLatch(1)
    private val release = CountDownLatch(1)

    @Test
    fun `only one racing process refreshes and a later process uses the rotated refresh token`() {
        holdRefresh()
        val connectionId = connectExpired()
        val processes = List(2) { start(connectionId, synchronize = true) }
        try {
            val outputs = processes.map { it.inputStream.bufferedReader() }
            // 두 JVM이 같은 파일을 읽고 잠금 직전까지 온 뒤에만 경쟁을 시작한다.
            outputs.forEach { assertEquals("LOCKING", it.readLine()) }
            processes.forEach { child -> child.outputStream.use { it.write(1) } }
            assertTrue(received.await(60, SECONDS))
            release.countDown()
            processes.forEach { it.awaitSuccess() }
            assertEquals(listOf("SUCCESS", AccessRefusal.TRY_LATER.name), outputs.map { it.readLine() }.sorted())
            outputs.forEach { assertNull(it.readLine()) }
        } finally {
            release.countDown()
            processes.forEach { it.destroyForcibly().waitFor() }
        }
        assertEquals(1, server.tokenRequests.size)
        val rotated = tokens!!.issued.refresh
        assertTrue(rotated == "refresh-canary-2")

        // 새 JVM은 직전 프로세스의 access를 쓸 수 없으므로 파일에 저장된 새 refresh로 갱신한다.
        val later = start(connectionId)
        try {
            later.awaitSuccess()
            assertEquals(listOf("LOCKING", "SUCCESS"), later.inputStream.bufferedReader().readLines())
        } finally {
            later.destroyForcibly().waitFor()
        }
        assertEquals(2, server.tokenRequests.size)
        assertTrue(server.tokenRequests.last()["refresh_token"] == rotated)
        assertTrue(tokens!!.issued.refresh == "refresh-canary-3")
    }

    @Test
    fun `lock held by another process is given up after the wait`() {
        holdRefresh()
        val process = start(connectExpired())
        try {
            assertTrue(received.await(60, SECONDS))
            var ran = false
            val failure = assertThrows(ConnectionException::class.java) { file.locked(Duration.ofMillis(200)) { ran = true } }
            assertTrue("다른 작업이" in failure.message!!, failure.message)
            assertFalse(ran)
            // 기다리다 만 것이 앞의 갱신을 방해하지 않는다
            release.countDown()
            process.awaitSuccess()
            assertEquals(listOf("LOCKING", "SUCCESS"), process.inputStream.bufferedReader().readLines())
            file.locked(Duration.ofSeconds(5)) { ran = true }
            assertTrue(ran)
        } finally {
            release.countDown()
            process.destroyForcibly().waitFor()
        }
        assertTrue(tokens!!.issued.refresh == "refresh-canary-2")
    }

    @Test
    fun `refresh cut off by a killed process is never repeated`() {
        holdRefresh()
        val connectionId = connectExpired()
        val process = start(connectionId)
        try {
            assertTrue(received.await(60, SECONDS))
        } finally {
            process.destroyForcibly().waitFor()
        }
        release.countDown()
        assertNotNull(tokens!!.refreshStartedAt)

        store.connect(connectionId, owner.userId)
        val access = ChatGptAccess(store, file, OAuthClient(server.endpoints))
        repeat(2) {
            val failure = assertThrows(AccessRefusedException::class.java) { access.accessToken(owner.userId, UsePurpose.USER_REQUEST) }
            assertEquals(AccessRefusal.RELOGIN_REQUIRED, failure.refusal)
        }
        assertEquals(ConnectionStatus.RELOGIN_REQUIRED, store.find()!!.status)
        assertNull(tokens)
        assertEquals(1, server.tokenRequests.size)
    }

    private fun start(connectionId: UUID, synchronize: Boolean = false): Process = ProcessBuilder(
        ProcessHandle.current().info().command().get(), "-cp", System.getProperty("java.class.path"),
        RefreshAttempt::class.java.name, dir.toString(), server.base, connectionId.toString(), owner.userId.toString(),
        synchronize.toString(),
    ).redirectError(ProcessBuilder.Redirect.INHERIT).start()

    private fun Process.awaitSuccess() {
        assertTrue(waitFor(60, SECONDS))
        assertEquals(0, exitValue())
    }

    /** 다른 JVM 은 실제 시계를 쓴다. */
    private fun connectExpired() = run {
        clock.now = Instant.now()
        connect(expiresIn = Duration.ZERO)
    }

    private fun holdRefresh() {
        server.onRefresh = {
            received.countDown()
            release.await()
            with(server) { it.replyTokens() }
        }
    }
}

/** 시험용 자식 JVM. 표준 출력은 잠금 신호와 결과 종류만 전달한다. */
object RefreshAttempt {
    @JvmStatic
    fun main(args: Array<String>) {
        val (dir, server, connectionId, user, synchronize) = args
        val owner = UUID.fromString(user)
        val store = FakeConnectionStore().apply { connect(UUID.fromString(connectionId), owner) }
        val file = CredentialFile { Path.of(dir) }
        val announcing = object : TokenFile by file {
            override fun <T> locked(wait: Duration, action: () -> T): T {
                println("LOCKING")
                if (synchronize.toBooleanStrict()) check(System.`in`.read() == 1)
                return file.locked(wait, action)
            }
        }
        val access = ChatGptAccess(store, announcing, OAuthClient(FakeAuthServer.endpoints(server)))
        val result = try {
            check(access.accessToken(owner, UsePurpose.USER_REQUEST).isNotBlank())
            "SUCCESS"
        } catch (refused: AccessRefusedException) {
            refused.refusal.name
        }
        println(result)
    }
}
