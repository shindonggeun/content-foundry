package foundry.adapter.persistence

import foundry.application.auth.ActiveSession
import foundry.application.auth.Actor
import foundry.application.auth.SessionStore
import foundry.application.auth.User
import foundry.application.auth.UserStore
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.jvm.optionals.getOrNull

/** `users`, `user_sessions` */
@Repository
class JdbcAuthStore(private val jdbc: JdbcClient) : UserStore, SessionStore {
    override fun findByLoginId(loginId: String): User? = jdbc
        .sql("SELECT id, login_id, password_hash, is_admin, enabled FROM users WHERE login_id = :loginId")
        .param("loginId", loginId)
        .query { rs, _ ->
            User(
                id = rs.uuid("id"),
                loginId = rs.getString("login_id"),
                passwordHash = rs.getString("password_hash"),
                admin = rs.getBoolean("is_admin"),
                enabled = rs.getBoolean("enabled"),
            )
        }
        .optional().getOrNull()

    override fun insertAdmin(loginId: String, passwordHash: String): Boolean = jdbc
        .sql(
            """
            INSERT INTO users (id, login_id, password_hash, is_admin)
            VALUES (:id, :loginId, :passwordHash, TRUE)
            ON CONFLICT (login_id) DO NOTHING
            """,
        )
        .param("id", UUID.randomUUID())
        .param("loginId", loginId)
        .param("passwordHash", passwordHash)
        .update() == 1

    override fun create(userId: UUID, tokenHash: String, ttl: Duration): Instant = jdbc
        .sql(
            """
            INSERT INTO user_sessions (id, user_id, token_hash, expires_at)
            VALUES (:id, :userId, :tokenHash, now() + :ttlSeconds * INTERVAL '1 second')
            RETURNING expires_at
            """,
        )
        .param("id", UUID.randomUUID())
        .param("userId", userId)
        .param("tokenHash", tokenHash)
        .param("ttlSeconds", ttl.toSeconds())
        .query { rs, _ -> rs.instant("expires_at") }
        .single()

    override fun findActive(tokenHash: String): ActiveSession? = jdbc
        .sql(
            """
            SELECT u.id, u.login_id, u.is_admin, s.expires_at
            FROM user_sessions s JOIN users u ON u.id = s.user_id
            WHERE s.token_hash = :tokenHash AND s.revoked_at IS NULL AND s.expires_at > now() AND u.enabled
            """,
        )
        .param("tokenHash", tokenHash)
        .query { rs, _ ->
            ActiveSession(
                Actor(rs.uuid("id"), rs.getString("login_id"), rs.getBoolean("is_admin")),
                rs.instant("expires_at"),
            )
        }
        .optional().getOrNull()

    override fun revoke(tokenHash: String) {
        jdbc.sql("UPDATE user_sessions SET revoked_at = now() WHERE token_hash = :tokenHash AND revoked_at IS NULL")
            .param("tokenHash", tokenHash)
            .update()
    }
}
