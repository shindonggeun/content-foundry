package foundry.support

import foundry.ContentFoundryApplication
import foundry.domainlayer.auth.application.port.out.PasswordHasher
import org.awaitility.Awaitility.await
import org.flywaydb.core.Flyway
import org.springframework.boot.builder.SpringApplicationBuilder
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
import java.time.Duration
import java.util.UUID

/**
 * 실제 PostgreSQL 에 migration 을 적용하고 API 서버를 띄운다.
 * 컨테이너와 컨텍스트를 테스트 클래스끼리 나눠 쓰므로 데이터는 임의의 slug 와 로그인 ID 로 나눈다.
 * 파일 저장소는 꺼져 있다. 필요하면 [StorageApiTest] 를 쓴다.
 */
@Target(AnnotationTarget.CLASS)
@Testcontainers
@EnabledWithDockerOrOnCi
@ActiveProfiles("api")
@ContextConfiguration(initializers = [PostgresSettings::class])
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "BOOTSTRAP_ADMIN_LOGIN_ID=",
        "BOOTSTRAP_ADMIN_PASSWORD=",
        "AUTH_COOKIE_SECURE=true",
        "STORAGE_ENDPOINT=",
        "STORAGE_BUCKET=",
        "STORAGE_ACCESS_KEY=",
        "STORAGE_SECRET_KEY=",
        "AUTH_MFA_REQUIRED=false",
        "AUTH_MFA_ENCRYPTION_KEY=",
        "AUTH_TRUSTED_PROXIES=",
        "PUSH_VAPID_PUBLIC_KEY=",
        "PUSH_VAPID_PRIVATE_KEY=",
        "PUSH_VAPID_SUBJECT=",
        "YOUTUBE_OAUTH_CLIENT_ID=",
        "YOUTUBE_OAUTH_CLIENT_SECRET=",
        "YOUTUBE_OAUTH_REDIRECT_URI=",
        "YOUTUBE_TOKEN_ENCRYPTION_KEY=",
        "YOUTUBE_TOKEN_PREVIOUS_KEYS=",
        "TEXT_PROVIDER=fake",
        "CHATGPT_MODEL=",
        "SEARCH_PROVIDER=fake",
        "SEARXNG_URL=",
        "FIRST_REVIEW_ACCEPT=true",
        "FIRST_REVIEW_GENERATE=",
        "RESEARCH_JOB_ACCEPT=true",
        "NARRATION_JOBS_ENABLED=",
    ],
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

    /** 같은 컨테이너의 빈 database [name] 을 만들고 migration 을 적용한다. */
    fun migratedDatabase(name: String): List<String> {
        connect().use { it.createStatement().execute("CREATE DATABASE $name") }
        val url = "jdbc:postgresql://${container.host}:${container.firstMappedPort}/$name"
        Flyway.configure().dataSource(url, container.username, container.password).load().migrate()
        return listOf("DB_URL=$url", "DB_USERNAME=${container.username}", "DB_PASSWORD=${container.password}")
    }

    /** 앱의 연결 풀을 쓰지 않는 연결. */
    fun connect(): Connection =
        DriverManager.getConnection(container.jdbcUrl, container.username, container.password)
}

/** 같은 DB 로 API 를 새로 띄운다. 재시작한 서버를 대신한다. */
fun <T> startApi(vararg settings: String, check: (ConfigurableApplicationContext) -> T): T {
    val defaults = TestPostgres.settings + listOf(
        "spring.profiles.active=api,test",
        "server.port=0",
        "BOOTSTRAP_ADMIN_LOGIN_ID=",
        "BOOTSTRAP_ADMIN_PASSWORD=",
        "AUTH_COOKIE_SECURE=true",
        "AUTH_MFA_REQUIRED=false",
        "AUTH_MFA_ENCRYPTION_KEY=",
        "AUTH_TRUSTED_PROXIES=",
        "PUSH_VAPID_PUBLIC_KEY=",
        "PUSH_VAPID_PRIVATE_KEY=",
        "PUSH_VAPID_SUBJECT=",
        "YOUTUBE_OAUTH_CLIENT_ID=",
        "YOUTUBE_OAUTH_CLIENT_SECRET=",
        "YOUTUBE_OAUTH_REDIRECT_URI=",
        "YOUTUBE_TOKEN_ENCRYPTION_KEY=",
        "YOUTUBE_TOKEN_PREVIOUS_KEYS=",
        "TEXT_PROVIDER=fake",
        "CHATGPT_MODEL=",
        "SEARCH_PROVIDER=fake",
        "SEARXNG_URL=",
        "FIRST_REVIEW_GENERATE=",
        "NARRATION_JOBS_ENABLED=",
    )
    // 같은 이름을 두 번 넘기면 쉼표로 합쳐지므로 뒤의 값만 남긴다
    val merged = (defaults + settings).associateBy { it.substringBefore('=') }.values
    return SpringApplicationBuilder(ContentFoundryApplication::class.java)
        .run(*merged.map { "--$it" }.toTypedArray())
        .use(check)
}

fun JdbcClient.addUser(passwords: PasswordHasher, admin: Boolean = false, enabled: Boolean = true): TestUser {
    val user = TestUser.random()
    sql("INSERT INTO users (id, login_id, password_hash, is_admin, enabled) VALUES (?, ?, ?, ?, ?)")
        .params(user.id, user.loginId, passwords.hash(user.password), admin, enabled).update()
    return user
}

fun JdbcClient.addMember(channel: UUID, user: TestUser, role: String) {
    sql("INSERT INTO channel_members (channel_id, user_id, role) VALUES (?, ?, ?)").params(channel, user.id, role).update()
}

/**
 * [block] 동안 [table] 에 쓴 행이 [condition] 에 맞으면 그 문장을 실패시킨다. [event] 는 INSERT 나 UPDATE 다.
 * 다른 테스트와 DB 를 나눠 쓰므로 [condition] 은 이 테스트의 행만 가리켜야 한다.
 */
fun <T> JdbcClient.whileFailing(event: String, table: String, condition: String, block: () -> T): T {
    val name = "fail_${UUID.randomUUID().toString().replace("-", "")}"
    sql(
        """
        CREATE FUNCTION $name() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN
            IF $condition THEN RAISE EXCEPTION 'failure for test'; END IF;
            RETURN NULL;
        END;
        $$
        """,
    ).update()
    try {
        sql("CREATE TRIGGER $name AFTER $event ON $table FOR EACH ROW EXECUTE FUNCTION $name()").update()
        return block()
    } finally {
        // 함수를 지우면 트리거도 함께 지워진다
        sql("DROP FUNCTION $name() CASCADE").update()
    }
}

/** 이 연결의 트랜잭션을 기다리는 다른 연결이 있는가. pg_stat_activity 는 트랜잭션 안에서 처음 읽은 값이 유지돼 쓰지 않는다. */
fun Connection.blocksAnother(): Boolean = createStatement().use { statement ->
    val sql = "SELECT count(*) FROM pg_locks WHERE NOT granted AND pg_backend_pid() = ANY (pg_blocking_pids(pid))"
    statement.executeQuery(sql).use { it.next() && it.getInt(1) > 0 }
}

/**
 * [table] 의 행 [id] 를 다른 연결에서 잠근 채 [block] 을 부른 뒤 커밋한다. `waiting(n)` 은 잠금을 기다리는 연결이 n 개가 될 때까지
 * 기다린다. 그래서 기다리는 순서를 정할 수 있다.
 */
fun <T> JdbcClient.whileLocked(
    id: UUID, table: String = "contents", block: (waiting: (Int) -> Unit) -> T,
): T = TestPostgres.connect().use { holder ->
    holder.autoCommit = false
    holder.createStatement().execute("SELECT 1 FROM $table WHERE id = '$id' FOR UPDATE")
    val result = block { expected ->
        await().atMost(Duration.ofSeconds(10)).until {
            val waiting = "pg_stat_activity WHERE datname = current_database() AND wait_event_type = 'Lock'"
            holder.blocksAnother() && count(waiting) == expected
        }
    }
    holder.commit()
    result
}

fun JdbcClient.count(sql: String, vararg params: Any): Int =
    sql("SELECT count(*) FROM $sql").params(*params).query(Int::class.java).single()
