package foundry.domainlayer.connection.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.connection.application.port.out.AuthServer
import foundry.domainlayer.connection.application.port.out.ConnectionStore
import foundry.domainlayer.connection.application.port.out.PastedSignIn
import foundry.domainlayer.connection.application.port.out.SignInAttempt
import foundry.domainlayer.connection.application.port.out.TokenFile
import foundry.domainlayer.connection.domain.model.ConnectionBlock
import foundry.domainlayer.connection.domain.model.ConnectionBlockedException
import foundry.domainlayer.connection.domain.model.ConnectionException
import foundry.domainlayer.connection.domain.model.SignInFailedException
import foundry.global.audit.AuditStore
import foundry.global.error.ActionNotAllowedException
import foundry.global.error.UnprocessableRequestException
import foundry.global.transaction.requireNoTransaction
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionOperations
import java.net.URI
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** [signInUri] 에는 식별자가 들어 있다. 문자열로 새지 않게 data class 로 두지 않는다. */
class StartedSignIn(val signInUri: URI, val expiresAt: Instant)

/**
 * 앱의 로그인. 관리자가 붙여넣은 주소로 연결을 마친다. 연결에는 최근 2단계 인증을 요구하지 않는다(ADR-065).
 *
 * 진행 중인 로그인은 이 프로세스의 메모리에만 둔다. PKCE 값을 저장하지 않으려는 것이고, 다시 뜨면 처음부터 로그인한다.
 */
@Service
@Profile("api")
class ChatGptAppSignIn(
    connections: ConnectionStore,
    file: TokenFile,
    auth: AuthServer,
    audit: AuditStore,
    transactions: TransactionOperations,
    private val signIn: PastedSignIn,
    private val state: ChatGptConnections,
    private val clock: Clock = Clock.systemUTC(),
) {
    /** 같은 시도인지는 동일성으로 본다. 비밀값이 있어 문자열로 바꾸지 않는다. */
    private class Pending(val hostId: String, val attempt: SignInAttempt, val expiresAt: Instant)

    private val log = LoggerFactory.getLogger(javaClass)
    private val newConnection = NewConnection(connections, file, auth, audit, transactions)

    /** 로그인 세션마다 하나. */
    private val pending = ConcurrentHashMap<UUID, Pending>()

    /** 앞 시도가 있으면 대신한다. */
    fun start(session: Session): StartedSignIn {
        requireAdmin(session.actor)
        requireNoTransaction()
        val saved = try {
            newConnection.prepare(SIGN_IN_WAIT)
        } catch (e: ConnectionBlockedException) {
            throw UnprocessableRequestException(mapOf("connection" to e.block.reason()))
        }
        val attempt = try {
            signIn.begin(saved)
        } catch (e: ConnectionException) {
            log.warn("ChatGPT 로그인을 시작하지 못했습니다: {}", e.message)
            throw UnprocessableRequestException(mapOf("signIn" to "OpenAI 의 로그인 서버를 확인하지 못했습니다. 잠시 뒤 다시 시작하세요"))
        }
        val now = clock.instant()
        pending.values.removeIf { now >= it.expiresAt }
        val started = Pending(saved.hostId, attempt, now.plus(LIFETIME))
        pending[session.sessionId] = started
        return StartedSignIn(attempt.signInUri, started.expiresAt)
    }

    /** [callbackUrl] 은 로그인이 끝난 뒤 브라우저 주소창에 남은 주소다. 연결의 주인은 [session] 의 사용자다. */
    fun complete(session: Session, callbackUrl: String, traceId: String): ConnectionState {
        requireAdmin(session.actor)
        requireNoTransaction()
        val current = pending[session.sessionId]?.takeIf { clock.instant() < it.expiresAt } ?: throw ended()
        val answer = current.attempt.read(callbackUrl) ?: throw UnprocessableRequestException(
            mapOf("callbackUrl" to "이 로그인의 주소가 아닙니다. 로그인한 뒤 주소창에 남은 주소 전체를 붙여넣으세요"),
        )
        // 교환보다 먼저 끝낸다. 동시에 보내거나 결과를 몰라 다시 보내도 교환은 하나다
        if (!pending.remove(session.sessionId, current)) throw ended()
        // 여기서 서버가 죽으면 이 줄이 유일한 흔적이다
        log.info("ChatGPT 로그인의 토큰 교환을 보냅니다")
        try {
            answer.finish { clientId, tokens ->
                newConnection.store(session.actor, current.hostId, clientId, tokens, SIGN_IN_WAIT, traceId)
            }
        } catch (e: SignInFailedException) {
            val reasons = e.reasons()
            // 화면이 먼저 끊겼을 수 있고, 응답에는 원인을 적지 않으므로 여기 남긴다
            log.warn("ChatGPT 로그인을 마치지 못했습니다{}: {}", reasons.keys, e.message)
            throw UnprocessableRequestException(reasons)
        }
        return state.status(session.actor)
    }

    private fun requireAdmin(actor: Actor) {
        if (!actor.admin) throw ActionNotAllowedException()
    }

    private fun ended() = UnprocessableRequestException(
        mapOf(
            "signIn" to "진행 중인 로그인이 없거나 5분이 지났습니다. 연결 상태를 다시 보세요. 연결되지 않았는데 ChatGPT 설정에 이 앱이 " +
                "남아 있으면 끊고, 처음부터 다시 로그인하세요",
        ),
    )

    /** 예외의 메시지는 명령의 안내라 화면에는 따로 적는다. */
    private fun SignInFailedException.reasons(): Map<String, String> = buildMap {
        when {
            block != null -> put("connection", block.reason())
            denied -> put("signIn", "로그인 화면에서 연결을 거부했습니다. 연결하려면 처음부터 다시 로그인하세요")
            else -> put("signIn", "로그인을 마치지 못했습니다. 연결 상태를 다시 보고, 연결되지 않았으면 처음부터 다시 로그인하세요")
        }
        if (remoteUnconfirmed) {
            put("remoteConnection", "OpenAI 쪽에 연결이 남아 있을 수 있습니다. ChatGPT 설정에서 이 앱의 연결을 확인하고 끊으세요")
        }
    }

    private fun ConnectionBlock.reason() = when (this) {
        ConnectionBlock.CONNECTED -> "이미 ChatGPT 에 연결되어 있습니다. 바꾸려면 먼저 연결을 해제하세요"
        ConnectionBlock.FOREIGN_TOKENS -> "서버의 토큰 폴더에 지금 연결의 것이 아닌 토큰이 있습니다. 앞 로그인이 저장 도중 멈췄을 때도 그렇습니다. 서버에서 확인해야 합니다"
    }

    private companion object {
        val LIFETIME: Duration = Duration.ofMinutes(5)

        /** 명령보다 짧게 기다린다. 화면 서버가 30초에 끊는다. */
        val SIGN_IN_WAIT: Duration = Duration.ofSeconds(10)
    }
}
