package foundry.domainlayer.auth.adapter.out.persistence

import foundry.domainlayer.auth.application.port.out.ActiveSession
import foundry.domainlayer.auth.application.port.out.ClientInfo
import foundry.domainlayer.auth.application.port.out.DeviceSession
import foundry.domainlayer.auth.application.port.out.SessionStore
import foundry.domainlayer.auth.application.port.out.User
import foundry.domainlayer.auth.application.port.out.UserStore
import foundry.domainlayer.auth.domain.model.Actor
import foundry.global.persistence.instant
import foundry.global.persistence.instantOrNull
import foundry.global.persistence.uuid
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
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

    @Transactional(propagation = Propagation.MANDATORY)
    override fun lockWithPassword(user: User): Boolean = jdbc
        .sql(
            """
            SELECT id FROM users WHERE id = :id AND password_hash = :passwordHash AND enabled
            FOR NO KEY UPDATE
            """,
        )
        .param("id", user.id)
        .param("passwordHash", user.passwordHash)
        .query(UUID::class.java)
        .optional().isPresent

    override fun updatePassword(userId: UUID, passwordHash: String) {
        jdbc.sql("UPDATE users SET password_hash = :passwordHash WHERE id = :id")
            .param("id", userId)
            .param("passwordHash", passwordHash)
            .update()
    }

    override fun create(userId: UUID, tokenHash: String, ttl: Duration, client: ClientInfo) {
        jdbc.sql(
            """
            INSERT INTO user_sessions (id, user_id, token_hash, expires_at, user_agent, client_address)
            VALUES (:id, :userId, :tokenHash, now() + :ttlSeconds * INTERVAL '1 second', :userAgent, :address)
            """,
        )
            .param("id", UUID.randomUUID())
            .param("userId", userId)
            .param("tokenHash", tokenHash)
            .param("ttlSeconds", ttl.toSeconds())
            .param("userAgent", client.userAgent)
            .param("address", client.address)
            .update()
    }

    override fun findActive(tokenHash: String): ActiveSession? = jdbc
        .sql(
            """
            SELECT s.id AS session_id, s.expires_at, s.mfa_verified_at, u.id, u.login_id, u.is_admin,
                   m.user_id IS NOT NULL AS mfa_enrolled
            FROM user_sessions s JOIN users u ON u.id = s.user_id
            LEFT JOIN user_mfa m ON m.user_id = u.id AND m.enabled_at IS NOT NULL
            WHERE s.token_hash = :tokenHash AND s.revoked_at IS NULL AND s.expires_at > statement_timestamp() AND u.enabled
            """,
        )
        .param("tokenHash", tokenHash)
        .query { rs, _ ->
            ActiveSession(
                sessionId = rs.uuid("session_id"),
                actor = Actor(rs.uuid("id"), rs.getString("login_id"), rs.getBoolean("is_admin")),
                expiresAt = rs.instant("expires_at"),
                mfaEnrolled = rs.getBoolean("mfa_enrolled"),
                mfaVerifiedAt = rs.instantOrNull("mfa_verified_at"),
            )
        }
        .optional().getOrNull()

    override fun listActive(userId: UUID): List<DeviceSession> = jdbc
        .sql(
            """
            SELECT id, created_at, expires_at, mfa_verified_at IS NOT NULL AS mfa_verified, user_agent, client_address
            FROM user_sessions
            WHERE user_id = :userId AND revoked_at IS NULL AND expires_at > now()
            ORDER BY created_at DESC, id
            LIMIT 50
            """,
        )
        .param("userId", userId)
        .query { rs, _ ->
            DeviceSession(
                sessionId = rs.uuid("id"),
                createdAt = rs.instant("created_at"),
                expiresAt = rs.instant("expires_at"),
                mfaVerified = rs.getBoolean("mfa_verified"),
                userAgent = rs.getString("user_agent"),
                clientAddress = rs.getString("client_address"),
            )
        }
        .list()

    override fun revokeById(userId: UUID, sessionId: UUID): Boolean = jdbc
        .sql(
            """
            UPDATE user_sessions SET revoked_at = now()
            WHERE id = :id AND user_id = :userId AND revoked_at IS NULL AND expires_at > now()
            """,
        )
        .param("id", sessionId)
        .param("userId", userId)
        .update() == 1

    override fun revokeOthers(userId: UUID, keep: UUID) {
        jdbc.sql(
            """
            UPDATE user_sessions SET revoked_at = now()
            WHERE user_id = :userId AND id <> :keep AND revoked_at IS NULL AND expires_at > now()
            """,
        )
            .param("userId", userId)
            .param("keep", keep)
            .update()
    }

    override fun isActive(sessionId: UUID): Boolean = jdbc
        .sql("SELECT count(*) FROM user_sessions WHERE id = :id AND revoked_at IS NULL AND expires_at > now()")
        .param("id", sessionId)
        .query(Int::class.java)
        .single() == 1

    override fun promote(sessionId: UUID, oldHash: String, newHash: String): Boolean = jdbc
        .sql(
            """
            UPDATE user_sessions SET token_hash = :newHash, mfa_verified_at = now()
            WHERE id = :id AND token_hash = :oldHash AND revoked_at IS NULL AND expires_at > now()
            """,
        )
        .param("id", sessionId)
        .param("oldHash", oldHash)
        .param("newHash", newHash)
        .update() == 1

    override fun rotate(sessionId: UUID, oldHash: String, newId: UUID, newHash: String): Instant? = jdbc
        .sql(
            """
            UPDATE user_sessions SET id = :newId, token_hash = :newHash
            WHERE id = :id AND token_hash = :oldHash AND revoked_at IS NULL AND expires_at > clock_timestamp()
            RETURNING clock_timestamp() AS rotated_at
            """,
        )
        .param("id", sessionId)
        .param("oldHash", oldHash)
        .param("newId", newId)
        .param("newHash", newHash)
        .query { rs, _ -> rs.instant("rotated_at") }
        .optional().getOrNull()

    override fun clearVerified(userId: UUID) {
        jdbc.sql(
            """
            UPDATE user_sessions SET mfa_verified_at = NULL
            WHERE user_id = :userId AND mfa_verified_at IS NOT NULL AND revoked_at IS NULL AND expires_at > now()
            """,
        )
            .param("userId", userId)
            .update()
    }

    override fun verifiedWithin(sessionId: UUID, window: Duration): Boolean = jdbc
        .sql(
            """
            SELECT EXISTS (
                SELECT 1
                FROM user_sessions s JOIN users u ON u.id = s.user_id
                JOIN user_mfa m ON m.user_id = u.id AND m.enabled_at IS NOT NULL
                WHERE s.id = :id AND s.revoked_at IS NULL AND s.expires_at > statement_timestamp() AND u.enabled
                  AND s.mfa_verified_at > statement_timestamp() - :windowSeconds * INTERVAL '1 second'
            )
            """,
        )
        .param("id", sessionId)
        .param("windowSeconds", window.toSeconds())
        .query(Boolean::class.java)
        .single()
}
