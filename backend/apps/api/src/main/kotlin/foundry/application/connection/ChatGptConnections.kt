package foundry.application.connection

import foundry.application.ActionNotAllowedException
import foundry.application.UnprocessableRequestException
import foundry.application.audit.AuditEvent
import foundry.application.audit.AuditStore
import foundry.application.auth.Actor
import foundry.application.auth.UserStore
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionOperations
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** DB 와 토큰 파일을 대조한 지금 상태. 연결한 적이 없으면 시각이 모두 null 이다. */
class ConnectionState(
    val status: ConnectionStatus,
    val connectedAt: Instant? = null,
    val lastRefreshedAt: Instant? = null,
    val scheduledUseConsentedAt: Instant? = null,
    val remoteRevocation: RemoteRevocation? = null,
)

/** 상태 조회, 해제, 예약 작업 동의. 모두 관리자만 쓴다. */
@Service
class ChatGptConnections(
    private val connections: ConnectionStore,
    private val file: TokenFile,
    private val auth: AuthServer,
    private val users: UserStore,
    private val audit: AuditStore,
    private val transactions: TransactionOperations,
    private val clock: Clock = Clock.systemUTC(),
) {
    fun status(actor: Actor): ConnectionState {
        requireAdmin(actor)
        return statusForCommand()
    }

    /** 권한을 확인하지 않는다. 이 서버에서 명령을 실행하는 운영자만 쓴다. */
    fun statusForCommand(): ConnectionState = stateOf(connections.find())

    /** 명령에 적은 로그인 ID 의 사용자. */
    fun operator(loginId: String): Actor {
        val user = users.findByLoginId(loginId.lowercase())
        if (user == null || !user.enabled || !user.admin) throw ConnectionException("활성 관리자의 로그인 ID 가 아닙니다.")
        return Actor(user.id, user.loginId, user.admin)
    }

    /**
     * 인증 서버에 해지를 요청하고, 결과와 상관없이 토큰을 지운다. DB 상태와 어긋난 토큰도 지운다.
     * 토큰을 지우지 못하면 해제하지 않고 실패한다.
     */
    fun disconnect(actor: Actor, traceId: String): ConnectionState {
        requireNoTransaction()
        requireAdmin(actor)
        return file.locked(DISCONNECT_WAIT) {
            val saved = file.read()
            val tokens = saved?.tokens
            val revoked = tokens != null && auth.revoke(checkNotNull(saved.clientId), tokens.issued.refresh)
            file.clearTokens()
            val connection = connections.find()
            val leftUnrevoked = tokens != null && !revoked
            when {
                connection == null ->
                    ConnectionState(ConnectionStatus.DISCONNECTED, remoteRevocation = RemoteRevocation.UNCONFIRMED.takeIf { leftUnrevoked })
                connection.status == ConnectionStatus.DISCONNECTED && !leftUnrevoked -> stateOf(connection)
                else -> {
                    val confirmed = revoked && tokens?.connectionId == connection.connectionId
                    transactions.executeWithoutResult {
                        connections.disconnect(
                            connection.connectionId,
                            if (confirmed) RemoteRevocation.CONFIRMED else RemoteRevocation.UNCONFIRMED,
                        )
                        audit.record(connectionEvent(actor, "PROVIDER_DISCONNECTED", connection.connectionId, traceId))
                    }
                    stateOf(connections.find())
                }
            }
        }
    }

    /** 연결한 본인만 켠다. 이미 켜져 있으면 처음 동의한 시각을 그대로 둔다. */
    fun consentToScheduledUse(actor: Actor, traceId: String): ConnectionState {
        requireAdmin(actor)
        val connection = connections.find()
        if (connection != null && connection.connectedBy != actor.userId) throw ActionNotAllowedException()
        requireConnected(connection)
        val connectionId = checkNotNull(connection).connectionId
        transactions.executeWithoutResult {
            if (connections.consentToScheduledUse(connectionId)) {
                audit.record(connectionEvent(actor, "SCHEDULED_USE_CONSENTED", connectionId, traceId))
            }
        }
        // 확인한 뒤 해제됐으면 켜지지 않는다
        return requireConnected(connections.find())
    }

    fun withdrawScheduledUse(actor: Actor, traceId: String): ConnectionState {
        requireAdmin(actor)
        val connectionId = connections.find()?.connectionId ?: return stateOf(null)
        transactions.executeWithoutResult {
            if (connections.withdrawScheduledUse(connectionId)) {
                audit.record(connectionEvent(actor, "SCHEDULED_USE_CONSENT_WITHDRAWN", connectionId, traceId))
            }
        }
        return stateOf(connections.find())
    }

    private fun requireAdmin(actor: Actor) {
        if (!actor.admin) throw ActionNotAllowedException()
    }

    private fun requireConnected(connection: ProviderConnection?): ConnectionState {
        val state = stateOf(connection)
        if (state.status != ConnectionStatus.CONNECTED) {
            throw UnprocessableRequestException(mapOf("connection" to "ChatGPT 에 연결된 상태가 아닙니다"))
        }
        return state
    }

    /** 잠그지 않고 읽기만 한다. 어긋난 DB 상태는 토큰을 쓰는 쪽이 고친다. */
    private fun stateOf(connection: ProviderConnection?): ConnectionState {
        if (connection == null) return ConnectionState(ConnectionStatus.DISCONNECTED)
        val unusable = connection.status == ConnectionStatus.CONNECTED && !holdsTokens(connection.connectionId)
        return ConnectionState(
            status = if (unusable) ConnectionStatus.RELOGIN_REQUIRED else connection.status,
            connectedAt = connection.connectedAt,
            lastRefreshedAt = connection.lastRefreshedAt,
            scheduledUseConsentedAt = connection.scheduledUseConsentedAt.takeUnless { unusable },
            remoteRevocation = connection.remoteRevocation,
        )
    }

    /** 막 시작한 갱신은 곧 끝나므로 연결된 것으로 본다. */
    private fun holdsTokens(connectionId: UUID): Boolean {
        val tokens = file.read()?.tokens
        if (tokens == null || tokens.connectionId != connectionId) return false
        return tokens.refreshStartedAt == null || clock.instant() <= tokens.refreshStartedAt.plus(REFRESH_LIMIT)
    }

    private companion object {
        val DISCONNECT_WAIT: Duration = Duration.ofSeconds(10)
        val REFRESH_LIMIT: Duration = Duration.ofSeconds(60)
    }
}

/** 채널과 상관없는 기록이다. 토큰과 client_id 는 넣지 않는다. */
internal fun connectionEvent(actor: Actor, action: String, connectionId: UUID, traceId: String) =
    AuditEvent(actor.userId, channelId = null, action, "PROVIDER_CONNECTION", connectionId, traceId)
