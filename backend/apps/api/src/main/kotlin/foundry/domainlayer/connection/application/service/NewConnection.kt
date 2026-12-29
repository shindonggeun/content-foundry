package foundry.domainlayer.connection.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.connection.application.port.out.AuthServer
import foundry.domainlayer.connection.application.port.out.ConnectionStore
import foundry.domainlayer.connection.application.port.out.TokenFile
import foundry.domainlayer.connection.domain.model.ConnectionBlock
import foundry.domainlayer.connection.domain.model.ConnectionBlockedException
import foundry.domainlayer.connection.domain.model.ConnectionStatus
import foundry.domainlayer.connection.domain.model.Credentials
import foundry.domainlayer.connection.domain.model.IssuedTokens
import foundry.domainlayer.connection.domain.model.StoredTokens
import foundry.global.audit.AuditStore
import org.slf4j.LoggerFactory
import org.springframework.transaction.support.TransactionOperations
import java.time.Duration
import java.util.UUID

/**
 * 로그인의 앞뒤. 명령과 앱이 함께 쓴다.
 *
 * 토큰 파일의 잠금 안에서 확인하고 바꾸므로 둘이 동시에 로그인해도 먼저 저장한 연결만 남는다.
 */
internal class NewConnection(
    private val connections: ConnectionStore,
    private val file: TokenFile,
    private val auth: AuthServer,
    private val audit: AuditStore,
    private val transactions: TransactionOperations,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /**
     * DB 와 토큰 폴더를 쓸 수 있는지 먼저 확인하고, 로그인에 쓸 등록 정보를 돌려준다.
     * @throws ConnectionBlockedException 이미 연결됐거나 이 연결의 것이 아닌 토큰이 있다
     */
    fun prepare(wait: Duration): Credentials = file.locked(wait) {
        val previous = connections.find()
        val missing = file.read()?.tokens == null
        removeLeftover()
        if (previous?.status == ConnectionStatus.CONNECTED && missing) {
            log.warn("DB 에는 연결되어 있지만 이 토큰 폴더에 토큰이 없습니다. CHATGPT_TOKEN_DIR 이 API 와 같은 폴더인지 확인하세요.")
        }
        if (previous?.status == ConnectionStatus.RELOGIN_REQUIRED) {
            log.warn("앞 연결이 원격에 남아 있을 수 있습니다. 필요하면 ChatGPT 설정에서 이 앱의 앞 연결을 끊으세요.")
        }
        file.read() ?: Credentials("urn:uuid:${UUID.randomUUID()}", clientId = null, tokens = null).also(file::write)
    }

    /**
     * 받은 토큰을 [actor] 의 연결로 저장한다. 실패하면 파일의 토큰을 지운다. 원격 해지는 토큰을 받은 쪽이 한다.
     * @throws ConnectionBlockedException 로그인하는 동안 다른 연결이 생겼다
     */
    fun store(actor: Actor, hostId: String, clientId: String, tokens: IssuedTokens, wait: Duration, traceId: String) =
        file.locked(wait) {
            // 로그인하는 동안 다른 창에서 끝낸 로그인이 있을 수 있다
            removeLeftover()
            val connectionId = UUID.randomUUID()
            try {
                file.write(Credentials(hostId, clientId, StoredTokens(connectionId, tokens)))
                transactions.executeWithoutResult {
                    connections.connect(connectionId, actor.userId)
                    audit.record(connectionEvent(actor, "PROVIDER_CONNECTED", connectionId, traceId))
                }
            } catch (e: Exception) {
                runCatching { file.clearTokens() }.onFailure(e::addSuppressed)
                throw e
            }
        }

    /** 쓸 수 있는 연결이거나 DB 에 없는 연결의 토큰이면 멈춘다. 같은 연결이 남긴 토큰은 한 번 해지해 보고 지운다. */
    private fun removeLeftover() {
        val connection = connections.find()
        val saved = file.read()
        val tokens = saved?.tokens ?: return
        if (connection?.connectionId != tokens.connectionId) {
            // 같은 OS 사용자가 다른 환경에서 쓰는 토큰일 수 있다
            throw ConnectionBlockedException(
                ConnectionBlock.FOREIGN_TOKENS,
                "토큰 폴더에 이 DB 의 연결이 아닌 토큰이 있습니다. 토큰 폴더(CHATGPT_TOKEN_DIR)와 DB 가 같은 환경의 것인지 확인하세요. " +
                    "맞으면 chatgpt logout 을 실행한 뒤 다시 로그인하세요.",
            )
        }
        val interrupted = tokens.refreshStartedAt != null
        if (connection.status == ConnectionStatus.CONNECTED && !interrupted) {
            throw ConnectionBlockedException(
                ConnectionBlock.CONNECTED, "이미 연결되어 있습니다. 다시 로그인하려면 먼저 chatgpt logout 을 실행하세요.",
            )
        }
        // 갱신이 중간에 끝났으면 서버가 새로 발급한 토큰은 해지하지 못했을 수 있다
        if (!auth.revoke(checkNotNull(saved.clientId), tokens.issued.refresh) || interrupted) {
            log.warn("앞서 남은 토큰의 원격 해지를 확인하지 못했습니다. 필요하면 ChatGPT 설정에서 이 앱의 연결을 끊으세요.")
        }
        file.clearTokens()
    }
}
