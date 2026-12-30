package foundry.domainlayer.connection.adapter.out.chatgpt

import com.sun.security.auth.module.UnixSystem
import foundry.domainlayer.connection.application.port.out.TokenFile
import foundry.domainlayer.connection.domain.model.ConnectionException
import foundry.domainlayer.connection.domain.model.Credentials
import foundry.domainlayer.connection.domain.model.IssuedTokens
import foundry.domainlayer.connection.domain.model.RefreshGrant
import foundry.domainlayer.connection.domain.model.StoredTokens
import org.slf4j.LoggerFactory
import tools.jackson.databind.JsonNode
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AccessDeniedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryFlag
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.attribute.UserPrincipal
import java.nio.file.attribute.UserPrincipalNotFoundException
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit.NANOSECONDS
import java.util.concurrent.locks.ReentrantLock

/**
 * 저장소 밖의 파일 하나에 갱신 정보만 둔다. 현재 사용자만 읽을 수 있고, 바꿀 때는 통째로 교체한다.
 *
 * [location] 은 처음 쓸 때 확인한다. 이 연결을 쓰지 않는 프로세스는 폴더가 없어도 뜬다.
 */
class CredentialFile(location: () -> Path) : TokenFile {
    private val log = LoggerFactory.getLogger(javaClass)
    private val dir by lazy { location().normalize().also(::requireOutsideRepository) }
    private val file get() = dir.resolve("credentials.json")

    override fun read(): Credentials? {
        val bytes = try {
            Files.readAllBytes(file)
        } catch (_: NoSuchFileException) {
            return null
        } catch (e: IOException) {
            throw ConnectionException("토큰 파일을 읽지 못했습니다(${e.javaClass.simpleName}).")
        }
        return decode(bytes, localAccess[file]).also { if (it == null) log.warn("토큰 파일이 손상됐습니다. 다시 로그인해야 합니다") }
    }

    /**
     * 잠금 파일은 JVM 잠금을 잡은 동안에만 연다. POSIX 파일 잠금은 프로세스 단위라, 같은 프로세스가 그 파일을
     * 열었다 닫기만 해도 풀린다.
     */
    override fun <T> locked(wait: Duration, action: () -> T): T {
        val deadline = System.nanoTime() + wait.toNanos()
        if (!JVM_LOCK.tryLock(wait.toNanos(), NANOSECONDS)) throw busy()
        try {
            return openLockFile().use { channel ->
                while (guarded { channel.tryLock() } == null) {
                    if (System.nanoTime() >= deadline) throw busy()
                    Thread.sleep(LOCK_POLL_MILLIS)
                }
                removeTemporaryFiles()
                action()
            }
        } finally {
            JVM_LOCK.unlock()
        }
    }

    override fun write(credentials: Credentials) = guarded {
        // 임시 파일도 만들 때부터 권한이 좁다. Windows 는 폴더의 ACL 을 물려받는다
        val temporary = dir.resolve("credentials-${UUID.randomUUID()}.tmp")
        try {
            FileChannel.open(temporary, setOf(CREATE_NEW, WRITE), *OWNER_FILE).use { channel ->
                if (!POSIX) requireOwnerOnlyAcl(temporary)
                val buffer = ByteBuffer.wrap(encode(credentials))
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            retryDenied { Files.move(temporary, file, ATOMIC_MOVE, REPLACE_EXISTING) }
            // 폴더까지 기록해야 전원이 나가도 옛 refresh token 으로 돌아가지 않는다. Windows 는 폴더를 열 수 없다
            if (POSIX) FileChannel.open(dir, READ).use { it.force(true) }
        } finally {
            Files.deleteIfExists(temporary)
        }
        // 원자 교체와 디렉터리 동기화가 모두 끝난 뒤에만 같은 JVM에서 공유한다.
        remember(credentials.tokens)
    }

    private class LocalAccess(val connectionId: UUID, val generation: UUID, val value: String)

    private fun remember(tokens: StoredTokens?) {
        val key = file
        val issued = tokens?.issued
        if (tokens == null || issued?.access == null || tokens.refreshStartedAt != null || issued.expiresAt <= issued.issuedAt) {
            localAccess.remove(key)
            return
        }
        val generation = issued.grant.generation
        localAccess[key] = LocalAccess(tokens.connectionId, generation, issued.access)
        // 만료 검사는 호출자의 시계로 한다. 호출이 끊겨도 메모리에 무기한 남기지 않는다.
        val lifetime = Duration.between(issued.issuedAt, issued.expiresAt).coerceIn(Duration.ZERO, Duration.ofHours(1))
        CompletableFuture.delayedExecutor(lifetime.toNanos(), NANOSECONDS).execute {
            localAccess.computeIfPresent(key) { _, current -> current.takeUnless { it.generation == generation } }
        }
    }

    override fun clearTokens() {
        localAccess.remove(file)
        val saved = read()
        if (saved == null) {
            guarded { Files.deleteIfExists(file) }
        } else if (saved.tokens != null) {
            write(saved.with(tokens = null))
        }
    }

    private fun busy() = ConnectionException("다른 작업이 토큰 파일을 쓰고 있습니다. 잠시 뒤 다시 시도하세요.")

    private fun openLockFile(): FileChannel = guarded {
        prepareDir()
        FileChannel.open(dir.resolve("credentials.lock"), setOf(CREATE, WRITE), *OWNER_FILE)
    }

    /** 저장하다 강제로 끝나면 토큰이 든 임시 파일이 남는다. */
    private fun removeTemporaryFiles() = guarded {
        Files.newDirectoryStream(dir, "credentials-*.tmp").use { left -> left.forEach(Files::deleteIfExists) }
    }

    private fun prepareDir() {
        Files.createDirectories(dir.parent)
        try {
            if (POSIX) Files.createDirectory(dir, OWNER_DIR) else Files.createDirectory(dir)
        } catch (e: FileAlreadyExistsException) {
            if (!Files.isDirectory(dir)) throw e
        }
        if (POSIX && Files.getAttribute(dir, "unix:uid") != UnixSystem().uid.toInt()) {
            throw ConnectionException("토큰 폴더(CHATGPT_TOKEN_DIR)의 소유자가 지금 실행한 OS 사용자가 아닙니다.")
        }
        // 다른 용도로 쓰던 폴더의 권한을 바꾸지 않는다
        if (!isOwnerOnly(dir) && Files.newDirectoryStream(dir).use { found -> found.any { !OWN_FILE.matches("${it.fileName}") } }) {
            throw ConnectionException("토큰 폴더(CHATGPT_TOKEN_DIR)에 다른 파일이 있고 다른 사용자도 볼 수 있습니다. 전용 폴더를 적으세요.")
        }
        if (POSIX) {
            Files.setPosixFilePermissions(dir, OWNER_DIR.value())
        } else {
            Files.getFileAttributeView(dir, AclFileAttributeView::class.java).acl = ownerOnlyAcl(currentWindowsUser())
            requireOwnerOnlyAcl(dir)
        }
    }

    private fun requireOwnerOnlyAcl(path: Path) {
        if (!isOwnerOnly(path)) throw ConnectionException("토큰 폴더의 접근 권한을 현재 사용자로 제한하지 못해 저장하지 않았습니다.")
    }

    private fun isOwnerOnly(path: Path): Boolean {
        if (POSIX) return OWNER_DIR.value().containsAll(Files.getPosixFilePermissions(path))
        val user = currentWindowsUser()
        val acl = Files.getFileAttributeView(path, AclFileAttributeView::class.java).acl
        return acl.isNotEmpty() && acl.all { it.principal() == user }
    }

    private fun <T> guarded(block: () -> T): T = try {
        block()
    } catch (e: IOException) {
        throw ConnectionException("토큰 파일을 저장하지 못했습니다(${e.javaClass.simpleName}).")
    }

    companion object {
        private val localAccess = ConcurrentHashMap<Path, LocalAccess>()

        /** 파일 잠금은 프로세스 사이에만 통하므로 같은 JVM 의 스레드는 이 잠금으로 막는다. */
        private val JVM_LOCK = ReentrantLock()
        private const val LOCK_POLL_MILLIS = 50L
        private const val MOVE_ATTEMPTS = 5
        private const val MOVE_RETRY_MILLIS = 20L
        private val OWN_FILE = Regex("credentials(\\.json|\\.lock|-.*\\.tmp)")
        private val POSIX = "posix" in FileSystems.getDefault().supportedFileAttributeViews()
        private val OWNER_DIR = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
        private val OWNER_FILE =
            if (POSIX) arrayOf(PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))) else emptyArray()

        fun defaultDir(osName: String, env: Map<String, String>, home: String): Path {
            val base = if (osName.startsWith("Windows")) {
                Path.of(env["LOCALAPPDATA"] ?: throw ConnectionException("LOCALAPPDATA 환경변수가 없습니다."))
            } else {
                Path.of(home, ".config")
            }
            return base.resolve("content-foundry").resolve("chatgpt")
        }

        /** Windows 에서는 다른 프로세스가 읽는 순간의 교체가 거절된다. 읽기는 금방 끝난다. */
        internal fun retryDenied(move: () -> Unit) {
            repeat(MOVE_ATTEMPTS - 1) {
                try {
                    return move()
                } catch (_: AccessDeniedException) {
                    Thread.sleep(MOVE_RETRY_MILLIS)
                }
            }
            move()
        }

        /**
         * 실수로 커밋하지 않게 저장소 안은 거절한다. worktree 의 `.git` 은 파일이다.
         * `~/.config` 를 dotfiles 저장소에 연결해 두기도 하므로 링크를 푼 위치도 본다.
         */
        private fun requireOutsideRepository(dir: Path) {
            if (!dir.isAbsolute) throw ConnectionException("토큰 폴더(CHATGPT_TOKEN_DIR)는 절대 경로여야 합니다.")
            val parents = generateSequence(dir) { it.parent }
            val real = parents.first { Files.exists(it) }.toRealPath()
            if ((parents + generateSequence(real) { it.parent }).any { Files.exists(it.resolve(".git")) }) {
                throw ConnectionException("토큰 폴더(CHATGPT_TOKEN_DIR)는 Git 저장소 밖에 있어야 합니다.")
            }
        }

        /** 현재 사용자 한 명만 허용하고, 안에 만드는 파일도 물려받게 한다. */
        internal fun ownerOnlyAcl(user: UserPrincipal): List<AclEntry> = listOf(
            AclEntry.newBuilder()
                .setType(AclEntryType.ALLOW)
                .setPrincipal(user)
                .setPermissions(*AclEntryPermission.values())
                .setFlags(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT)
                .build(),
        )

        internal fun currentWindowsUser(): UserPrincipal {
            val name = System.getenv("USERNAME") ?: System.getProperty("user.name")
            val lookup = FileSystems.getDefault().userPrincipalLookupService
            val domain = System.getenv("USERDOMAIN") ?: return lookup.lookupPrincipalByName(name)
            return try {
                lookup.lookupPrincipalByName("$domain\\$name")
            } catch (_: UserPrincipalNotFoundException) {
                lookup.lookupPrincipalByName(name)
            }
        }

        private fun encode(credentials: Credentials): ByteArray {
            val root = json.createObjectNode().put("hostId", credentials.hostId)
            credentials.clientId?.let { root.put("clientId", it) }
            credentials.tokens?.let {
                val grant = it.issued.grant
                val tokens = root.putObject("tokens").put("connectionId", it.connectionId.toString())
                    .put("generation", grant.generation.toString()).put("refresh", grant.refresh)
                    .put("issuedAt", grant.issuedAt.toString()).put("expiresAt", grant.expiresAt.toString())
                it.refreshStartedAt?.let { at -> tokens.put("refreshStartedAt", at.toString()) }
                it.retryAt?.let { at -> tokens.put("retryAt", at.toString()) }
            }
            return json.writeValueAsBytes(root)
        }

        /** 한 값이라도 읽을 수 없으면 null. 갱신 표시를 놓치고 토큰을 쓰지 않게 한다. */
        private fun decode(bytes: ByteArray, cached: LocalAccess?): Credentials? = try {
            val root = json.readTree(bytes)
            Credentials(
                hostId = root.get("hostId").stringValue(),
                clientId = root.get("clientId")?.stringValue(),
                tokens = root.get("tokens")?.let { tokens ->
                    val id = UUID.fromString(tokens.get("connectionId").stringValue())
                    // 예전 파일의 access는 무시하고 다음 잠금 쓰기에서 제거한다.
                    val generation = tokens.get("generation")?.let { UUID.fromString(it.stringValue()) } ?: id
                    val grant = RefreshGrant(
                        refresh = tokens.get("refresh").stringValue(),
                        issuedAt = tokens.instant("issuedAt")!!,
                        expiresAt = tokens.instant("expiresAt")!!,
                        generation = generation,
                    )
                    val started = tokens.instant("refreshStartedAt")
                    val access = cached?.takeIf {
                        started == null && it.connectionId == id && it.generation == generation
                    }?.value
                    StoredTokens(
                        connectionId = id,
                        issued = IssuedTokens(access, grant),
                        refreshStartedAt = started,
                        retryAt = tokens.instant("retryAt"),
                    )
                },
            )
        } catch (_: RuntimeException) {
            null
        }

        private fun JsonNode.instant(field: String): Instant? = get(field)?.let { Instant.parse(it.stringValue()) }
    }
}
