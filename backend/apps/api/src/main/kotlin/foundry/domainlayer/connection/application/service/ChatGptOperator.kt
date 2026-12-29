package foundry.domainlayer.connection.application.service

import foundry.domainlayer.auth.application.port.out.UserStore
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.connection.application.port.out.ConnectionStore
import foundry.domainlayer.connection.application.port.out.TokenFile
import foundry.domainlayer.connection.domain.model.ConnectionException
import foundry.domainlayer.connection.domain.model.ConnectionStatus
import java.time.Clock

/** 이 서버에서 명령을 실행하는 운영자가 쓴다. 권한을 확인하지 않으므로 `cli` 역할에만 등록한다. */
class ChatGptOperator(
    private val users: UserStore,
    private val connections: ConnectionStore,
    private val file: TokenFile,
    private val clock: Clock = Clock.systemUTC(),
) {
    /** 명령에 적은 로그인 ID 의 사용자. */
    fun actor(loginId: String): Actor {
        val user = users.findByLoginId(loginId.lowercase())
        if (user == null || !user.enabled || !user.admin) throw ConnectionException("활성 관리자의 로그인 ID 가 아닙니다.")
        return Actor(user.id, user.loginId, user.admin)
    }

    fun status(): ConnectionState = connectionState(connections.find(), file, clock.instant())

    /** DB 의 연결이 쓰지 않는 토큰이 파일에 남아 있는지. */
    fun hasLeftoverTokens(): Boolean {
        val tokens = file.read()?.tokens ?: return false
        val connection = connections.find()
        return connection?.connectionId != tokens.connectionId || connection.status == ConnectionStatus.DISCONNECTED
    }
}
