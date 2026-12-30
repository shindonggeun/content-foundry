package foundry.domainlayer.connection.adapter.out.chatgpt

import foundry.domainlayer.connection.domain.model.ConnectionException
import foundry.domainlayer.connection.domain.model.Credentials
import foundry.support.ChatGptFixture
import foundry.support.FakeAuthServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.springframework.boot.test.system.CapturedOutput
import java.net.URI
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.util.concurrent.CountDownLatch

/** 토큰 파일의 위치, 권한, 잠금. */
class CredentialFileTest : ChatGptFixture() {
    private val posix = "posix" in FileSystems.getDefault().supportedFileAttributeViews()

    @Test
    fun `files are readable only by the owner`() {
        Files.createDirectories(dir)
        if (posix) Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwxr-xr-x"))
        connect()

        val stored = Files.readString(dir.resolve("credentials.json"))
        assertFalse("access" in stored)
        assertTrue("refresh-canary-1" in stored)
        val files = Files.list(dir).use { it.toList() }
        assertEquals(setOf("credentials.json", "credentials.lock"), files.map { it.fileName.toString() }.toSet())
        if (posix) {
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir)))
            files.forEach { assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(it))) }
        } else {
            val principals = (files + dir).flatMap { Files.getFileAttributeView(it, AclFileAttributeView::class.java).acl }.map { it.principal() }
            assertEquals(setOf(CredentialFile.currentWindowsUser()), principals.toSet())
        }
    }

    @Test
    fun `temporary file left by a crash is removed`() {
        connect()
        val left = dir.resolve("credentials-old.tmp")
        Files.writeString(left, "refresh-canary")
        file.locked(WAIT) {}
        assertFalse(Files.exists(left))
        assertNotNull(tokens)
    }

    @Test
    fun `clearing keeps the registration`() {
        connect()
        file.locked(WAIT) { file.clearTokens() }
        val saved = file.read()!!
        assertEquals(listOf("urn:uuid:host-canary", FakeAuthServer.CLIENT_ID, null), listOf(saved.hostId, saved.clientId, saved.tokens))
        assertFalse("refresh" in Files.readString(dir.resolve("credentials.json")))
    }

    @Test
    fun `damaged file holds no usable token and can be cleared`(output: CapturedOutput) {
        connect(refreshStartedAt = clock.now)
        val path = dir.resolve("credentials.json")
        val whole = Files.readString(path)
        // 갱신 표시를 읽을 수 없으면 토큰도 쓰지 않는다
        listOf(whole.dropLast(9), whole.replace("${clock.now}\"}", "soon\"}"), "[]", "").forEach {
            Files.writeString(path, it)
            assertNull(file.read(), it)
        }
        assertTrue("토큰 파일이 손상됐습니다" in output.all)
        file.locked(WAIT) { file.clearTokens() }
        assertFalse(Files.exists(path))
    }

    @Test
    fun `unreadable file is an error, not a missing connection`() {
        Files.createDirectories(dir.resolve("credentials.json"))
        assertThrows(ConnectionException::class.java) { file.read() }
    }

    @Test
    fun `lock is given up after the wait`() {
        val held = CountDownLatch(1)
        val done = CountDownLatch(1)
        val holder = Thread.startVirtualThread { file.locked(WAIT) { held.countDown(); done.await() } }
        held.await()
        var ran = false
        assertThrows(ConnectionException::class.java) { CredentialFile { dir }.locked(Duration.ofMillis(100)) { ran = true } }
        assertFalse(ran)
        done.countDown()
        holder.join()
        file.locked(WAIT) { ran = true }
        assertTrue(ran)
    }

    @Test
    fun `reading does not create the folder`() {
        assertNull(file.read())
        assertFalse(Files.exists(home.resolve("content-foundry")))
    }

    @Test
    fun `folder must be absolute and outside a repository`() {
        val repository = Files.createDirectories(home.resolve("repository"))
        val worktree = Files.createDirectories(home.resolve("worktree"))
        Files.createDirectory(repository.resolve(".git"))
        Files.writeString(worktree.resolve(".git"), "gitdir: elsewhere")
        listOf(Path.of("tokens"), repository, repository.resolve("a/b"), worktree.resolve("a"), home.resolve("x/../repository/a")).forEach {
            val refused = CredentialFile { it }
            assertThrows(ConnectionException::class.java, { refused.read() }, "$it")
            assertThrows(ConnectionException::class.java, { refused.locked(WAIT) { refused.write(Credentials("host", null, null)) } }, "$it")
        }
        assertEquals(listOf(".git"), Files.list(repository).use { files -> files.map { it.fileName.toString() }.toList() })
        assertFalse(Files.exists(Path.of("tokens")))
    }

    @Test
    fun `folder linked into a repository is refused`() {
        assumeTrue(posix)
        val dotfiles = Files.createDirectories(home.resolve("dotfiles/config"))
        Files.createDirectory(home.resolve("dotfiles/.git"))
        val config = Files.createSymbolicLink(home.resolve(".config"), dotfiles)
        assertRefused("Git 저장소 밖", config.resolve("content-foundry/chatgpt"))
        assertEquals(0, Files.list(dotfiles).use { it.count() })

        val outside = Files.createDirectory(home.resolve("outside"))
        val link = Files.createSymbolicLink(home.resolve("link"), outside)
        CredentialFile { link.resolve("chatgpt") }.locked(WAIT) {}
        assertTrue(Files.exists(outside.resolve("chatgpt")))
    }

    @Test
    fun `folder used for something else is left alone`() {
        assumeTrue(posix)
        val shared = Files.createDirectory(home.resolve("shared"))
        val open = PosixFilePermissions.fromString("rwxr-x---")
        Files.setPosixFilePermissions(shared, open)
        Files.writeString(shared.resolve("notes.txt"), "")
        assertRefused("전용 폴더", shared)
        assertEquals(open, Files.getPosixFilePermissions(shared))

        // 우리 파일만 있으면 좁히고, 이미 좁으면 다른 파일이 있어도 된다
        Files.move(shared.resolve("notes.txt"), shared.resolve("credentials-old.tmp"))
        CredentialFile { shared }.locked(WAIT) {}
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(shared)))
        Files.writeString(shared.resolve("notes.txt"), "")
        CredentialFile { shared }.locked(WAIT) {}
    }

    @Test
    fun `folder of another user is refused`() {
        assumeTrue(posix)
        val root = Files.getAttribute(home, "unix:uid") == 0
        // root 만 소유자를 바꿀 수 있고, root 가 아니면 `/usr` 가 남의 폴더다
        val foreign = if (root) Files.createDirectory(home.resolve("foreign")).also { Files.setAttribute(it, "unix:uid", 12345) } else Path.of("/usr")
        assertRefused("소유자", foreign)
    }

    @Test
    fun `replacement denied by a reader is tried again`() {
        var attempts = 0
        CredentialFile.retryDenied { if (++attempts < 3) throw AccessDeniedException("credentials.json") }
        assertEquals(3, attempts)
        attempts = 0
        assertThrows(AccessDeniedException::class.java) { CredentialFile.retryDenied { attempts++; throw AccessDeniedException("x") } }
        assertEquals(5, attempts)
        attempts = 0
        assertThrows(NoSuchFileException::class.java) { CredentialFile.retryDenied { attempts++; throw NoSuchFileException("x") } }
        assertEquals(1, attempts)
    }

    @Test
    fun `default folder is per user`() {
        val windows = CredentialFile.defaultDir("Windows 11", mapOf("LOCALAPPDATA" to "/local"), "/home/me")
        assertEquals(Path.of("/local/content-foundry/chatgpt"), windows)
        assertEquals(Path.of("/home/me/.config/content-foundry/chatgpt"), CredentialFile.defaultDir("Linux", emptyMap(), "/home/me"))
    }

    @Test
    fun `windows acl allows only one principal`() {
        val user = FileSystems.getDefault().userPrincipalLookupService.lookupPrincipalByName(System.getProperty("user.name"))
        val entry = CredentialFile.ownerOnlyAcl(user).single()
        assertEquals(AclEntryType.ALLOW, entry.type())
        assertEquals(user, entry.principal())
    }

    @Test
    fun `production trusts only the https auth host`() {
        val trusts = Endpoints.OPENAI.trusts
        assertTrue(trusts(URI("https://auth.openai.com/jwks")))
        listOf(
            "http://auth.openai.com/jwks", "https://auth.openai.com.example.test/jwks", "https://example.test/jwks",
            "https://auth.openai.com@example.test/jwks", "https://user@auth.openai.com/jwks", "https://auth.openai.com:8443/jwks",
        ).forEach { assertFalse(trusts(URI(it)), it) }
    }

    private fun assertRefused(reason: String, path: Path) {
        val failure = assertThrows(ConnectionException::class.java) { CredentialFile { path }.locked(WAIT) {} }
        assertTrue(reason in failure.message!!, failure.message)
    }

    private companion object {
        val WAIT: Duration = Duration.ofSeconds(5)
    }
}
