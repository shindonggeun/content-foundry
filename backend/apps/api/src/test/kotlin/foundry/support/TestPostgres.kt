package foundry.support

import foundry.application.auth.PasswordHasher
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.util.TestPropertyValues
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.ContextConfiguration
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import java.sql.Connection
import java.sql.DriverManager

/**
 * 실제 PostgreSQL 에 migration 을 적용하고 API 서버를 띄운다.
 * 컨테이너와 컨텍스트를 테스트 클래스끼리 나눠 쓰므로 데이터는 임의의 slug 와 로그인 ID 로 나눈다.
 */
@Target(AnnotationTarget.CLASS)
@Testcontainers
@EnabledWithDockerOrOnCi
@ActiveProfiles("api")
@ContextConfiguration(initializers = [PostgresSettings::class])
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["BOOTSTRAP_ADMIN_LOGIN_ID=", "BOOTSTRAP_ADMIN_PASSWORD=", "AUTH_COOKIE_SECURE=true"],
)
annotation class PostgresApiTest

class PostgresSettings : ApplicationContextInitializer<ConfigurableApplicationContext> {
    override fun initialize(context: ConfigurableApplicationContext) {
        TestPropertyValues.of(TestPostgres.settings).applyTo(context)
    }
}

/** 처음 쓸 때 시작한다. 클래스가 끝나도 멈추지 않고, JVM 이 끝나면 Testcontainers 가 지운다. */
object TestPostgres {
    private val container by lazy { PostgreSQLContainer("postgres:17.9-alpine").apply { start() } }

    val settings: List<String>
        get() = listOf(
            "DB_URL=${container.jdbcUrl}",
            "DB_USERNAME=${container.username}",
            "DB_PASSWORD=${container.password}",
        )

    /** 앱의 연결 풀을 쓰지 않는 연결. */
    fun connect(): Connection =
        DriverManager.getConnection(container.jdbcUrl, container.username, container.password)
}

fun JdbcClient.addUser(passwords: PasswordHasher, admin: Boolean = false, enabled: Boolean = true): TestUser {
    val user = TestUser.random()
    sql("INSERT INTO users (id, login_id, password_hash, is_admin, enabled) VALUES (?, ?, ?, ?, ?)")
        .params(user.id, user.loginId, passwords.hash(user.password), admin, enabled).update()
    return user
}

fun JdbcClient.count(sql: String, vararg params: Any): Int =
    sql("SELECT count(*) FROM $sql").params(*params).query(Int::class.java).single()
