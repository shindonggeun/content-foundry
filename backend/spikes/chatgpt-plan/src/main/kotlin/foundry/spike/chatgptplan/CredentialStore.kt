package foundry.spike.chatgptplan

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryFlag
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.attribute.UserPrincipal
import java.nio.file.attribute.UserPrincipalNotFoundException
import java.time.Instant
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** 값이 로그에 찍히지 않도록 data class 로 만들지 않는다. */
class Tokens(val access: String, val refresh: String, val expiresAt: Instant, val planAllowed: Boolean)

/** [hostId] 는 이 PC 의 `ext_agent_host_id`, [clientId] 는 등록 후 발급받은 값이다. 로그아웃해도 둘은 남는다. */
class Credentials(val hostId: String, val clientId: String?, val tokens: Tokens?) {
    fun withTokens(clientId: String, tokens: Tokens) = Credentials(hostId, clientId, tokens)

    fun withoutTokens() = Credentials(hostId, clientId, null)
}

/** 저장소 밖의 파일 하나에 자격 증명을 둔다. 현재 사용자만 읽을 수 있고, 바꿀 때는 통째로 교체한다. */
class CredentialStore(private val dir: Path) {
    private val file = dir.resolve("credentials.json")

    fun read(): Credentials? {
        val bytes = try {
            if (!Files.exists(file)) return null
            Files.readAllBytes(file)
        } catch (_: IOException) {
            throw SpikeException("자격 증명 파일을 읽지 못했습니다.")
        }
        return decode(bytes) ?: throw SpikeException("자격 증명 파일이 손상됐습니다. 파일을 지우고 다시 로그인하세요.")
    }

    /** 다른 스레드나 프로세스와 겹치지 않게 실행한다. 안에서 다시 읽은 값을 기준으로 바꿔야 한다. */
    fun <T> locked(block: () -> T): T = JVM_LOCK.withLock {
        val channel = guarded {
            prepareDir()
            val attributes = if (POSIX) arrayOf(OWNER_FILE) else emptyArray()
            FileChannel.open(dir.resolve("credentials.lock"), setOf(CREATE, WRITE), *attributes)
        }
        channel.use {
            guarded {
                it.lock()
                // 저장하다 강제로 끝나면 토큰이 든 임시 파일이 남는다
                Files.newDirectoryStream(dir, "credentials-*.tmp").use { left -> left.forEach(Files::deleteIfExists) }
            }
            block()
        }
    }

    /** [locked] 안에서만 부른다. */
    fun write(credentials: Credentials) = guarded {
        // 임시 파일도 만들 때부터 권한이 좁다. Windows 는 폴더의 ACL 을 물려받는다
        val temporary = dir.resolve("credentials-${UUID.randomUUID()}.tmp")
        try {
            val attributes = if (POSIX) arrayOf(OWNER_FILE) else emptyArray()
            FileChannel.open(temporary, setOf(CREATE_NEW, WRITE), *attributes).use { channel ->
                if (!POSIX) requireOwnerOnlyAcl(temporary)
                val buffer = ByteBuffer.wrap(encode(credentials))
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            Files.move(temporary, file, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temporary)
        }
        Unit
    }

    private fun prepareDir() {
        Files.createDirectories(dir.parent)
        try {
            if (POSIX) Files.createDirectory(dir, OWNER_DIR) else Files.createDirectory(dir)
        } catch (e: FileAlreadyExistsException) {
            if (!Files.isDirectory(dir)) throw e
        }
        if (POSIX) {
            Files.setPosixFilePermissions(dir, OWNER_DIR.value())
        } else {
            Files.getFileAttributeView(dir, AclFileAttributeView::class.java).acl = ownerOnlyAcl(currentWindowsUser())
            requireOwnerOnlyAcl(dir)
        }
    }

    private fun requireOwnerOnlyAcl(path: Path) {
        val user = currentWindowsUser()
        val acl = Files.getFileAttributeView(path, AclFileAttributeView::class.java).acl
        if (acl.isEmpty() || acl.any { it.principal() != user }) {
            throw SpikeException("자격 증명 폴더의 접근 권한을 현재 사용자로 제한하지 못해 저장하지 않았습니다.")
        }
    }

    private fun <T> guarded(block: () -> T): T = try {
        block()
    } catch (e: IOException) {
        throw SpikeException("자격 증명 파일을 저장하지 못했습니다(${e.javaClass.simpleName}).")
    }

    companion object {
        /** 파일 잠금은 프로세스 사이에만 통하므로 같은 JVM 의 스레드는 이 잠금으로 막는다. */
        private val JVM_LOCK = ReentrantLock()
        private val POSIX = "posix" in FileSystems.getDefault().supportedFileAttributeViews()
        private val OWNER_DIR = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
        private val OWNER_FILE = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))

        fun defaultDir(osName: String, env: Map<String, String>, home: String): Path {
            val base = if (osName.startsWith("Windows")) {
                Path.of(env["LOCALAPPDATA"] ?: throw SpikeException("LOCALAPPDATA 환경변수가 없습니다."))
            } else {
                Path.of(home, ".config")
            }
            return base.resolve("content-foundry").resolve("chatgpt-plan")
        }

        /** 현재 사용자 한 명만 허용하고, 안에 만드는 파일도 물려받게 한다. */
        fun ownerOnlyAcl(user: UserPrincipal): List<AclEntry> = listOf(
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
            val root = json.createObjectNode().put("hostId", credentials.hostId).put("clientId", credentials.clientId)
            credentials.tokens?.let {
                root.putObject("tokens").put("access", it.access).put("refresh", it.refresh)
                    .put("expiresAt", it.expiresAt.epochSecond).put("planAllowed", it.planAllowed)
            }
            return json.writeValueAsBytes(root)
        }

        private fun decode(bytes: ByteArray): Credentials? {
            val root = parseJson(bytes) ?: return null
            val tokens = root.get("tokens")?.let {
                Tokens(
                    it.text("access") ?: return null,
                    it.text("refresh") ?: return null,
                    Instant.ofEpochSecond(it.get("expiresAt")?.takeIf { at -> at.isNumber }?.asLong() ?: return null),
                    it.get("planAllowed")?.asBoolean() ?: return null,
                )
            }
            return Credentials(root.text("hostId") ?: return null, root.text("clientId"), tokens)
        }
    }
}
