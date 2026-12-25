package foundry.spike.chatgptplan

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.time.Clock
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors

class SessionTest : SpikeTest() {
    @Test
    fun `refresh replaces both tokens and the new one works`() {
        connect()
        val before = store.read()!!.tokens!!

        assertEquals(0, run("refresh"), output)

        val after = store.read()!!.tokens!!
        assertNotEquals(before.access, after.access)
        assertNotEquals(before.refresh, after.refresh)
        val request = server.tokenRequests.single()
        assertEquals(setOf("grant_type", "client_id", "refresh_token", "resource"), request.keys)
        assertEquals(before.refresh, request["refresh_token"])
        assertTrue(output.contains("access token: 바뀜\nrefresh token: 바뀜"), output)
        assertTrue(output.contains("모델 목록 조회: 성공(2개)"))
    }

    @Test
    fun `concurrent callers refresh an expiring token once`() {
        connect(expiresAt = Instant.now().plusSeconds(60))
        val callers = 4
        val barrier = CyclicBarrier(callers)
        Executors.newFixedThreadPool(callers).use { pool ->
            val tokens = (1..callers).map {
                pool.submit(Callable {
                    // 프로세스마다 따로 만든 것처럼 저장소를 나눈다
                    val own = CredentialStore(home.resolve("content-foundry/chatgpt-plan"))
                    val auth = AuthServer(server.endpoints, Http(Timeouts()), Clock.systemUTC())
                    barrier.await()
                    Session(own, auth, Clock.systemUTC()).accessToken()
                })
            }.map { it.get() }
            assertEquals(setOf("access-canary-2"), tokens.toSet())
        }
        assertEquals(1, server.tokenRequests.size)
    }

    @ParameterizedTest
    @ValueSource(
        strings = ["invalid_grant", "invalid_refresh_token", "token_expired", "refresh_token_expired", "refresh_token_invalidated", "refresh_token_reused"],
    )
    fun `dead refresh token clears the tokens but keeps the client id`(code: String) {
        connect()
        server.refreshError = 400 to code

        assertEquals(1, run("refresh"))
        assertTrue(output.contains("login 을 다시 실행하세요"))
        assertNull(store.read()!!.tokens)
        assertEquals(FakeOpenAi.CLIENT_ID, store.read()!!.clientId)
        assertEquals(1, server.tokenRequests.size)
    }

    @Test
    fun `other refresh failure keeps the tokens and is not retried`() {
        connect()
        server.refreshError = 503 to "server_error"

        assertEquals(1, run("refresh"))
        assertEquals("access-canary-1", accessToken())
        assertEquals(1, server.tokenRequests.size)
    }

    @Test
    fun `refresh that drops the plan scope blocks the api`() {
        connect()
        server.scope = "openid"

        assertEquals(1, run("refresh"))
        assertFalse(store.read()!!.tokens!!.planAllowed)
        assertEquals(0, server.modelRequests.get())
    }

    @Test
    fun `logout revokes the refresh token and keeps the registration`() {
        connect()

        assertEquals(0, run("logout"))
        assertEquals(
            mapOf("token" to "refresh-canary-1", "token_type_hint" to "refresh_token", "client_id" to FakeOpenAi.CLIENT_ID),
            server.revokeRequests.single(),
        )
        assertTrue(output.contains("원격 연결도 해지했습니다"))
        assertNull(store.read()!!.tokens)
        assertEquals(FakeOpenAi.CLIENT_ID, store.read()!!.clientId)
        assertEquals(0, run("logout"))
        assertEquals(1, server.revokeRequests.size)
    }

    @Test
    fun `failed revocation clears local tokens and tells the user what to do`() {
        connect()
        server.revokeStatus = 500

        assertEquals(1, run("logout"))
        assertTrue(output.contains("ChatGPT 설정에서 이 앱의 연결을 끊으세요"))
        assertNull(store.read()!!.tokens)
    }

    @Test
    fun `status shows only connection, remaining time and plan`() {
        assertEquals(0, run("status"))
        assertEquals("연결: 안 됨\n", output)
        assertFalse(Files.exists(home.resolve("content-foundry")))

        connect(expiresAt = Instant.now().plusSeconds(630))
        assertEquals(0, run("status"))
        assertTrue(output.endsWith("연결: 됨\naccess token: 10분 남음\n플랜 사용 권한: 있음\n"), output)
        assertEquals(0, server.tokenRequests.size + server.modelRequests.get())
    }

    @Test
    fun `credential files are readable only by the owner`() {
        val dir = home.resolve("content-foundry/chatgpt-plan")
        Files.createDirectories(dir)
        val posix = "posix" in FileSystems.getDefault().supportedFileAttributeViews()
        if (posix) Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwxr-xr-x"))
        connect()

        val files = Files.list(dir).use { it.toList() }
        assertEquals(setOf("credentials.json", "credentials.lock"), files.map { it.fileName.toString() }.toSet())
        if (posix) {
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir)))
            files.forEach { assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(it))) }
        } else {
            val principals = (files + dir).flatMap { Files.getFileAttributeView(it, AclFileAttributeView::class.java).acl }.map { it.principal() }
            assertEquals(setOf(CredentialStore.currentWindowsUser()), principals.toSet())
        }
    }

    @Test
    fun `leftover temporary file is removed`() {
        connect()
        val left = home.resolve("content-foundry/chatgpt-plan/credentials-old.tmp")
        Files.writeString(left, "refresh-canary")
        assertEquals(0, run("logout"))
        assertFalse(Files.exists(left))
    }

    @Test
    fun `damaged credential file is reported without its content`() {
        connect()
        Files.writeString(home.resolve("content-foundry/chatgpt-plan/credentials.json"), "{\"tokens\":\"canary")

        assertEquals(1, run("models"))
        assertTrue(output.contains("손상"))
    }

    @Test
    fun `credentials live outside the repository`() {
        val windows = CredentialStore.defaultDir("Windows 11", mapOf("LOCALAPPDATA" to "/local"), "/home/me")
        assertEquals(Path.of("/local/content-foundry/chatgpt-plan"), windows)
        assertEquals(Path.of("/home/me/.config/content-foundry/chatgpt-plan"), CredentialStore.defaultDir("Linux", emptyMap(), "/home/me"))
    }

    @Test
    fun `windows acl allows only one principal`() {
        val user = FileSystems.getDefault().userPrincipalLookupService.lookupPrincipalByName(System.getProperty("user.name"))
        val entry = CredentialStore.ownerOnlyAcl(user).single()
        assertEquals(AclEntryType.ALLOW, entry.type())
        assertEquals(user, entry.principal())
    }
}
