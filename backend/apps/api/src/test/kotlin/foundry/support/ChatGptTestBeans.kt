package foundry.support

import foundry.domainlayer.connection.adapter.out.chatgpt.CredentialFile
import foundry.domainlayer.connection.adapter.out.chatgpt.Endpoints
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary
import java.nio.file.Files
import java.nio.file.Path

/** 컨텍스트가 닫히면 지운다. */
class TestTokenDir : AutoCloseable {
    val path: Path = Files.createTempDirectory("chatgpt-test")

    override fun close() {
        path.toFile().deleteRecursively()
    }
}

/**
 * 실제 인증 서버와 개발자의 토큰 폴더 대신 가짜 서버와 임시 폴더를 쓴다.
 * 앱과 같은 패키지라 컴포넌트 스캔이 찾는다. 테스트가 띄우는 모든 컨텍스트에 적용되므로 따로 import 하지 않는다.
 */
@Configuration(proxyBeanMethods = false)
class ChatGptTestBeans {
    @Bean
    fun fakeAuthServer() = FakeAuthServer()

    @Bean
    fun testTokenDir() = TestTokenDir()

    @Bean
    @Primary
    fun fakeEndpoints(server: FakeAuthServer): Endpoints = server.endpoints

    @Bean
    @Primary
    fun testCredentialFile(dir: TestTokenDir) = CredentialFile { dir.path }
}
