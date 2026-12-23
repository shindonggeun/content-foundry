package foundry

import foundry.adapter.provider.FakeProvider
import foundry.application.provider.ProviderPort
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.security.core.userdetails.UserDetailsService
import org.springframework.security.web.SecurityFilterChain
import org.springframework.web.context.WebApplicationContext

/** 같은 코드가 프로필에 따라 다른 프로세스로 뜨고, 역할이 없으면 뜨지 않는다. */
class RoleStartupTest {
    @ParameterizedTest
    @ValueSource(strings = ["", "api", "api,orchestrator", "api,test"])
    fun `api serves http behind security without a provider`(profiles: String) =
        start(profiles, "--spring.flyway.enabled=false").use { context ->
            assertTrue(context is WebApplicationContext)
            assertEquals(1, context.count<SecurityFilterChain>())
            assertEquals(0, context.count<UserDetailsService>(), "임시 비밀번호 사용자가 없어야 한다")
            assertEquals(0, context.count<ProviderPort>())
        }

    @Test
    fun `orchestrator has neither http nor a provider`() = start("orchestrator").use { context ->
        assertBackground(context)
        assertEquals(0, context.count<ProviderPort>())
    }

    @Test
    fun `worker has only the fake provider`() = start("worker", "--PROVIDER_MODE=fake").use { context ->
        assertBackground(context)
        assertEquals(
            listOf(FakeProvider::class),
            context.getBeansOfType(ProviderPort::class.java).values.map { it::class },
        )
    }

    @Test
    fun `worker does not start with an unknown provider`() {
        assertThrows(Exception::class.java) { start("worker", "--PROVIDER_MODE=openai").close() }
    }

    @ParameterizedTest
    @CsvSource(
        "workr; 모르는 프로필",
        "api,workr; 모르는 프로필",
        "dev; 중 하나가 필요합니다",
        "api,worker; 함께 켤 수 없습니다",
        "orchestrator,worker; 함께 켤 수 없습니다",
        delimiter = ';',
    )
    fun `wrong roles stop before anything else starts`(profiles: String, reason: String) {
        // DB 주소가 틀려도 역할 오류가 먼저 나온다
        val failure = assertThrows(IllegalStateException::class.java) {
            start(profiles, "--PROVIDER_MODE=fake", "--DB_URL=jdbc:h2:tcp://127.0.0.1:1/none").close()
        }
        assertTrue(reason in failure.message.orEmpty(), failure.message)
    }

    private fun assertBackground(context: ConfigurableApplicationContext) {
        assertEquals(false, context is WebApplicationContext)
        assertEquals(0, context.count<SecurityFilterChain>())
        assertEquals(0, context.count<Flyway>(), "migration 은 API 만 실행한다")
    }

    private inline fun <reified T : Any> ConfigurableApplicationContext.count() =
        getBeanNamesForType(T::class.java).size

    private fun start(profiles: String, vararg args: String): ConfigurableApplicationContext {
        return SpringApplicationBuilder(ContentFoundryApplication::class.java).run(
            "--DB_URL=jdbc:h2:mem:role;MODE=PostgreSQL",
            "--DB_USERNAME=sa",
            "--DB_PASSWORD=",
            "--server.port=0",
            // 빈 값도 넘겨야 backend/.env 의 spring.profiles.active 를 덮고 기본 프로필로 뜬다
            "--spring.profiles.active=$profiles",
            *args,
        )
    }
}
