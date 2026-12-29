package foundry.cli

import foundry.application.connection.AuthServer
import foundry.application.connection.BrowserSignIn
import foundry.application.connection.ChatGptLogin
import foundry.application.connection.ChatGptOperator
import foundry.application.connection.ConnectionStore
import foundry.application.connection.TokenFile
import foundry.domainlayer.auth.application.port.out.UserStore
import foundry.global.audit.AuditStore
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import org.springframework.transaction.support.TransactionOperations

/** 명령에서만 쓰는 유스케이스. 다른 역할에는 등록하지 않는다. */
@Configuration(proxyBeanMethods = false)
@Profile("cli")
class ChatGptCliConfig {
    @Bean
    fun chatGptOperator(users: UserStore, connections: ConnectionStore, file: TokenFile) = ChatGptOperator(users, connections, file)

    @Bean
    fun chatGptLogin(
        connections: ConnectionStore,
        file: TokenFile,
        auth: AuthServer,
        browser: BrowserSignIn,
        audit: AuditStore,
        transactions: TransactionOperations,
    ) = ChatGptLogin(connections, file, auth, browser, audit, transactions)
}
