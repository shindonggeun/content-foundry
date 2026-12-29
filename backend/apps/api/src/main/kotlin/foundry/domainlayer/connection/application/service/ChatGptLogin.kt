package foundry.domainlayer.connection.application.service

import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.connection.application.port.out.AuthServer
import foundry.domainlayer.connection.application.port.out.BrowserSignIn
import foundry.domainlayer.connection.application.port.out.ConnectionStore
import foundry.domainlayer.connection.application.port.out.LOCK_WAIT
import foundry.domainlayer.connection.application.port.out.TokenFile
import foundry.global.audit.AuditStore
import foundry.global.error.ActionNotAllowedException
import foundry.global.transaction.requireNoTransaction
import org.springframework.transaction.support.TransactionOperations
import java.net.URI

/** 명령의 로그인. 세션이 없으므로 `cli` 역할에만 등록한다. 앱의 로그인은 [ChatGptAppSignIn] 이다. */
class ChatGptLogin(
    connections: ConnectionStore,
    file: TokenFile,
    auth: AuthServer,
    private val browser: BrowserSignIn,
    audit: AuditStore,
    transactions: TransactionOperations,
) {
    private val newConnection = NewConnection(connections, file, auth, audit, transactions)

    /** 브라우저에서 열 주소는 [announce] 로 알린다. */
    fun login(operator: Actor, port: Int?, traceId: String, announce: (URI) -> Unit) {
        requireNoTransaction()
        if (!operator.admin) throw ActionNotAllowedException()
        val saved = newConnection.prepare(LOCK_WAIT)
        browser.signIn(saved, port, announce) { clientId, tokens ->
            newConnection.store(operator, saved.hostId, clientId, tokens, LOCK_WAIT, traceId)
        }
    }
}
