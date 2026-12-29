package foundry.domainlayer.connection.adapter.out.chatgpt

import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import java.nio.file.Path
import java.time.Duration

/** 기동할 때는 파일도 네트워크도 건드리지 않는다. */
@Configuration(proxyBeanMethods = false)
class ChatGptConfig {
    @Bean
    fun chatGptEndpoints() = Endpoints.OPENAI

    @Bean
    fun credentialFile(@Value("\${foundry.chatgpt.token-dir}") tokenDir: String) = CredentialFile {
        if (tokenDir.isNotEmpty()) Path.of(tokenDir)
        else CredentialFile.defaultDir(System.getProperty("os.name"), System.getenv(), System.getProperty("user.home"))
    }

    @Bean
    fun oauthClient(endpoints: Endpoints) = OAuthClient(endpoints)

    @Bean
    @Profile("cli")
    fun oauthSignIn(endpoints: Endpoints, client: OAuthClient) = OAuthSignIn(endpoints, client)

    /**
     * 화면 서버가 30초에 끊으므로 요청마다 짧게 기다린다. 그 클라이언트는 빈으로 두지 않는다.
     * 빈이 둘이면 [OAuthClient] 를 주입받는 곳이 어느 것인지 고르지 못한다.
     */
    @Bean
    @Profile("api")
    fun pastedSignIn(endpoints: Endpoints) =
        PastedOAuthSignIn(endpoints, OAuthClient(endpoints, requestTimeout = Duration.ofSeconds(10)))
}
