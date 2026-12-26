package foundry.support

import foundry.adapter.chatgpt.CredentialFile
import foundry.adapter.chatgpt.Endpoints
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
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

/** 실제 인증 서버와 개발자의 토큰 폴더 대신 가짜 서버와 임시 폴더를 쓴다. */
@TestConfiguration(proxyBeanMethods = false)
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
