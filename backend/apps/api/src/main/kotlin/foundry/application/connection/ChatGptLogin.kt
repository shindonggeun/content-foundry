package foundry.application.connection

import foundry.application.ActionNotAllowedException
import foundry.application.audit.AuditStore
import foundry.application.auth.Actor
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionOperations
import java.net.URI
import java.util.UUID

/** 브라우저 로그인으로 새로 연결한다. 명령에서만 쓰고 웹 서버에는 이 경로가 없다. */
@Service
@Profile("cli")
class ChatGptLogin(
    private val connections: ConnectionStore,
    private val file: TokenFile,
    private val auth: AuthServer,
    private val browser: BrowserSignIn,
    private val audit: AuditStore,
    private val transactions: TransactionOperations,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** 브라우저에서 열 주소는 [announce] 로 알린다. DB 와 토큰 폴더를 쓸 수 있는지 먼저 확인한다. */
    fun login(operator: Actor, port: Int?, traceId: String, announce: (URI) -> Unit) {
        requireNoTransaction()
        if (!operator.admin) throw ActionNotAllowedException()
        val saved = file.locked(LOCK_WAIT) {
            removeLeftover()
            file.read() ?: Credentials("urn:uuid:${UUID.randomUUID()}", clientId = null, tokens = null).also(file::write)
        }
        browser.signIn(saved, port, announce) { clientId, tokens ->
            val connectionId = UUID.randomUUID()
            store(operator, Credentials(saved.hostId, clientId, StoredTokens(connectionId, tokens)), connectionId, traceId)
        }
    }

    /** 실패하면 파일의 토큰을 지운다. 원격 해지는 [BrowserSignIn] 이 한다. */
    private fun store(operator: Actor, credentials: Credentials, connectionId: UUID, traceId: String) = file.locked(LOCK_WAIT) {
        // 로그인하는 동안 다른 창에서 끝낸 로그인이 있을 수 있다
        removeLeftover()
        try {
            file.write(credentials)
            transactions.executeWithoutResult {
                connections.connect(connectionId, operator.userId)
                audit.record(connectionEvent(operator, "PROVIDER_CONNECTED", connectionId, traceId))
            }
        } catch (e: Exception) {
            runCatching { file.clearTokens() }.onFailure(e::addSuppressed)
            throw e
        }
    }

    /** 쓸 수 있는 연결이면 멈춘다. 중간에 끝난 로그인이나 갱신이 남긴 토큰은 한 번 해지해 보고 지운다. */
    private fun removeLeftover() {
        val connection = connections.find()
        val saved = file.read()
        val tokens = saved?.tokens ?: return
        val usable = connection?.status == ConnectionStatus.CONNECTED &&
            connection.connectionId == tokens.connectionId && tokens.refreshStartedAt == null
        if (usable) throw ConnectionException("이미 연결되어 있습니다. 다시 로그인하려면 먼저 chatgpt logout 을 실행하세요.")
        if (!auth.revoke(checkNotNull(saved.clientId), tokens.issued.refresh)) {
            log.warn("앞서 남은 토큰의 원격 해지를 확인하지 못했습니다. 필요하면 ChatGPT 설정에서 이 앱의 연결을 끊으세요.")
        }
        file.clearTokens()
    }
}
