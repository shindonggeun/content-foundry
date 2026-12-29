package foundry.domainlayer.connection.adapter.out.persistence

import foundry.domainlayer.connection.application.port.out.ConnectionStore
import foundry.domainlayer.connection.domain.model.ConnectionStatus
import foundry.domainlayer.connection.domain.model.ProviderConnection
import foundry.domainlayer.connection.domain.model.RemoteRevocation
import foundry.global.persistence.instant
import foundry.global.persistence.instantOrNull
import foundry.global.persistence.uuid
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.util.UUID
import kotlin.jvm.optionals.getOrNull

/** `provider_connections` 의 CHATGPT 행. 연결한 사용자의 권한은 물을 때마다 `users` 에서 읽는다. */
@Repository
class JdbcConnectionStore(private val jdbc: JdbcClient) : ConnectionStore {
    override fun find(): ProviderConnection? = jdbc
        .sql(
            """
            SELECT c.connection_id, c.status, c.connected_by, u.enabled AND u.is_admin AS owner_active,
                   c.connected_at, c.last_refreshed_at, c.scheduled_use_consented_at, c.remote_revocation
            FROM provider_connections c JOIN users u ON u.id = c.connected_by
            WHERE c.provider = 'CHATGPT'
            """,
        )
        .query { rs, _ ->
            ProviderConnection(
                connectionId = rs.uuid("connection_id"),
                status = ConnectionStatus.valueOf(rs.getString("status")),
                connectedBy = rs.uuid("connected_by"),
                ownerActive = rs.getBoolean("owner_active"),
                connectedAt = rs.instant("connected_at"),
                lastRefreshedAt = rs.instantOrNull("last_refreshed_at"),
                scheduledUseConsentedAt = rs.instantOrNull("scheduled_use_consented_at"),
                remoteRevocation = rs.getString("remote_revocation")?.let(RemoteRevocation::valueOf),
            )
        }
        .optional().getOrNull()

    override fun connect(connectionId: UUID, userId: UUID) {
        jdbc.sql(
            """
            INSERT INTO provider_connections (provider, connection_id, status, connected_by)
            VALUES ('CHATGPT', :connectionId, 'CONNECTED', :userId)
            ON CONFLICT (provider) DO UPDATE
            SET connection_id = EXCLUDED.connection_id, status = EXCLUDED.status, connected_by = EXCLUDED.connected_by,
                connected_at = EXCLUDED.connected_at, updated_at = EXCLUDED.updated_at,
                last_refreshed_at = NULL, scheduled_use_consented_at = NULL, remote_revocation = NULL
            """,
        )
            .param("connectionId", connectionId)
            .param("userId", userId)
            .update()
    }

    override fun markRefreshed(connectionId: UUID) {
        change("last_refreshed_at = now()", "status = 'CONNECTED'", connectionId)
    }

    override fun requireRelogin(connectionId: UUID) {
        change("status = 'RELOGIN_REQUIRED', scheduled_use_consented_at = NULL", "status = 'CONNECTED'", connectionId)
    }

    override fun disconnect(connectionId: UUID, revocation: RemoteRevocation): Boolean = jdbc
        .sql(
            """
            UPDATE provider_connections
            SET status = 'DISCONNECTED', scheduled_use_consented_at = NULL, remote_revocation = :revocation, updated_at = now()
            WHERE connection_id = :connectionId
              AND (status <> 'DISCONNECTED' OR (remote_revocation = 'UNCONFIRMED' AND :revocation = 'CONFIRMED'))
            """,
        )
        .param("connectionId", connectionId)
        .param("revocation", revocation.name)
        .update() == 1

    override fun consentToScheduledUse(connectionId: UUID): Boolean = change(
        "scheduled_use_consented_at = now()", "status = 'CONNECTED' AND scheduled_use_consented_at IS NULL", connectionId,
    )

    override fun withdrawScheduledUse(connectionId: UUID): Boolean =
        change("scheduled_use_consented_at = NULL", "scheduled_use_consented_at IS NOT NULL", connectionId)

    /** [assignments] 와 [condition] 은 이 클래스의 고정된 글만 받는다. 바꿨으면 true. */
    private fun change(assignments: String, condition: String, connectionId: UUID): Boolean = jdbc
        .sql("UPDATE provider_connections SET $assignments, updated_at = now() WHERE connection_id = :connectionId AND $condition")
        .param("connectionId", connectionId)
        .update() == 1
}
