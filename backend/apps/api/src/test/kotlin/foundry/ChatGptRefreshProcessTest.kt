package foundry

import foundry.adapter.chatgpt.OAuthClient
import foundry.application.connection.AccessRefusal
import foundry.application.connection.AccessRefusedException
import foundry.application.connection.ChatGptAccess
import foundry.application.connection.ConnectionException
import foundry.application.connection.ConnectionStatus
import foundry.application.connection.UsePurpose
import foundry.support.ChatGptFixture
import foundry.support.RefreshProcess
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS

/** 서로 다른 JVM 이 같은 토큰 파일을 쓴다. */
class ChatGptRefreshProcessTest : ChatGptFixture() {
    private val received = CountDownLatch(1)
    private val release = CountDownLatch(1)

    @Test
    fun `two processes that meet an expired token refresh it once`() {
        holdRefresh()
        val connectionId = connectExpired()
        val processes = List(2) { RefreshProcess.start(dir, server, connectionId, owner.userId) }
        try {
            val outputs = processes.map { it.inputStream.bufferedReader() }
            // 둘 다 만료된 토큰을 읽었고 하나가 갱신을 보낸 뒤에만 응답한다
            outputs.forEach { assertEquals("LOCKING", it.readLine()) }
            assertTrue(received.await(60, SECONDS))
            release.countDown()
            assertEquals(List(2) { "TOKEN access-canary-2" }, outputs.map { it.readLine() })
            processes.forEach { assertEquals(0, it.waitFor()) }
        } finally {
            processes.forEach { it.destroyForcibly() }
        }
        assertEquals(1, server.tokenRequests.size)
        assertEquals("refresh-canary-2", tokens!!.issued.refresh)
    }

    @Test
    fun `lock held by another process is given up after the wait`() {
        holdRefresh()
        val process = RefreshProcess.start(dir, server, connectExpired(), owner.userId)
        try {
            assertTrue(received.await(60, SECONDS))
            var ran = false
            val failure = assertThrows(ConnectionException::class.java) { file.locked(Duration.ofMillis(200)) { ran = true } }
            assertTrue("다른 작업이" in failure.message!!, failure.message)
            assertFalse(ran)
            // 기다리다 만 것이 앞의 갱신을 방해하지 않는다
            release.countDown()
            assertEquals(0, process.waitFor())
            file.locked(Duration.ofSeconds(5)) { ran = true }
            assertTrue(ran)
        } finally {
            process.destroyForcibly()
        }
        assertEquals("refresh-canary-2", tokens!!.issued.refresh)
    }

    @Test
    fun `refresh cut off by a killed process is never repeated`() {
        holdRefresh()
        val connectionId = connectExpired()
        val process = RefreshProcess.start(dir, server, connectionId, owner.userId)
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
