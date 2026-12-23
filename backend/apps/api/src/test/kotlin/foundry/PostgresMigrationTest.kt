package foundry

import foundry.support.EnabledWithDockerOrOnCi
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.ActiveProfiles
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import java.util.UUID

/** P0-02: 빈 PostgreSQL 에 migration 을 적용하고 다시 실행해도 바뀌지 않는다. */
@Testcontainers
@EnabledWithDockerOrOnCi
@ActiveProfiles("api")
@SpringBootTest(properties = ["DB_USERNAME=unused", "DB_PASSWORD=unused"])
class PostgresMigrationTest @Autowired constructor(
    private val jdbc: JdbcClient,
    private val flyway: Flyway,
) {
    @Test
    fun `migrations apply once to an empty database`() {
        assertEquals("1", flyway.info().current().version.version)
        assertEquals(0, flyway.migrate().migrationsExecuted)
    }

    @Test
    fun `channel slug rules are enforced by the database`() {
        insertChannel("it-science")
        assertThrows(DataIntegrityViolationException::class.java) { insertChannel("it-science") }
        assertThrows(DataIntegrityViolationException::class.java) { insertChannel("Not Valid") }
    }

    private fun insertChannel(slug: String) =
        jdbc.sql("INSERT INTO channels (id, slug, locale, zone_id) VALUES (?, ?, 'ko-KR', 'Asia/Seoul')")
            .params(UUID.randomUUID(), slug).update()

    companion object {
        @Container
        @ServiceConnection
        @JvmStatic
        val postgres = PostgreSQLContainer("postgres:17.9-alpine")
    }
}
