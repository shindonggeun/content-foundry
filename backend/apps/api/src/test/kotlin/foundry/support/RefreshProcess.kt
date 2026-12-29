package foundry.support

import foundry.domainlayer.connection.adapter.out.chatgpt.CredentialFile
import foundry.domainlayer.connection.adapter.out.chatgpt.OAuthClient
import foundry.domainlayer.connection.application.port.out.TokenFile
import foundry.domainlayer.connection.application.service.ChatGptAccess
import foundry.domainlayer.connection.domain.model.UsePurpose
import java.nio.file.Path
import java.time.Duration
import java.util.UUID

/**
 * 독립된 JVM 에서 access token 을 한 번 요청한다. 만료된 토큰을 읽고 잠그기 직전에 `LOCKING`, 끝나면 `TOKEN <값>` 을 적는다.
 * DB 는 메모리로 대신하므로 연결 ID 와 사용자를 인자로 받는다.
 */
object RefreshProcess {
    @JvmStatic
    fun main(args: Array<String>) {
        val (dir, server, connectionId, owner) = args
        val store = FakeConnectionStore().apply { connect(UUID.fromString(connectionId), UUID.fromString(owner)) }
        val file = CredentialFile { Path.of(dir) }
        val announcing = object : TokenFile by file {
            override fun <T> locked(wait: Duration, action: () -> T): T {
                println("LOCKING")
                return file.locked(wait, action)
            }
        }
        val access = ChatGptAccess(store, announcing, OAuthClient(FakeAuthServer.endpoints(server)))
        println("TOKEN ${access.accessToken(UUID.fromString(owner), UsePurpose.USER_REQUEST)}")
    }

    fun start(dir: Path, server: FakeAuthServer, connectionId: UUID, owner: UUID): Process = ProcessBuilder(
        ProcessHandle.current().info().command().get(), "-cp", System.getProperty("java.class.path"),
        RefreshProcess::class.java.name, dir.toString(), server.base, connectionId.toString(), owner.toString(),
    ).redirectError(ProcessBuilder.Redirect.INHERIT).start()
}
