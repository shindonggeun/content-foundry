package foundry.domainlayer.connection.adapter.out.persistence

import foundry.domainlayer.connection.application.port.out.NewYouTubeAttempt
import foundry.domainlayer.connection.application.port.out.NewYouTubeConnection
import foundry.domainlayer.connection.application.port.out.UsedYouTubeAttempt
import foundry.domainlayer.connection.application.port.out.YouTubeConnectionStore
import foundry.domainlayer.connection.domain.model.RemoteRevocation
import foundry.domainlayer.connection.domain.model.SealedSecret
import foundry.domainlayer.connection.domain.model.YouTubeChannel
import foundry.domainlayer.connection.domain.model.YouTubeChannelInUseException
import foundry.domainlayer.connection.domain.model.YouTubeConnection
import foundry.domainlayer.connection.domain.model.YouTubeConnectionStatus
import foundry.global.persistence.instant
import foundry.global.persistence.instantOrNull
import foundry.global.persistence.uuid
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.jvm.optionals.getOrNull

/** `channel_connections` 의 YOUTUBE 행과 `youtube_oauth_attempts`. 시각은 모두 DB 서버의 것이다. */
@Repository
class JdbcYouTubeConnectionStore(private val jdbc: JdbcClient) : YouTubeConnectionStore {
    override fun requireActive(channelId: UUID) {
        jdbc.sql("SELECT require_active_target(?, NULL)").param(channelId).query { _, _ -> Unit }.single()
    }

    override fun startAttempt(attempt: NewYouTubeAttempt, lifetime: Duration): Instant {
        // 끝난 지 하루가 넘은 남의 시도도 함께 치운다
        jdbc.sql(
            """
            DELETE FROM youtube_oauth_attempts
            WHERE (channel_id = :channelId AND user_id = :userId) OR expires_at < now() - INTERVAL '1 day'
            """,
        )
            .param("channelId", attempt.channelId)
            .param("userId", attempt.userId)
            .update()
        return jdbc.sql(
            """
            INSERT INTO youtube_oauth_attempts
                (id, state_hash, channel_id, user_id, session_id, verifier_ciphertext, key_id, created_at, expires_at)
            VALUES (:id, :stateHash, :channelId, :userId, :sessionId, :verifier, :keyId, now(), now() + :seconds * INTERVAL '1 second')
            RETURNING expires_at
            """,
        )
            .param("id", attempt.id)
            .param("stateHash", attempt.stateHash)
            .param("channelId", attempt.channelId)
            .param("userId", attempt.userId)
            .param("sessionId", attempt.sessionId)
            .param("verifier", attempt.verifier.bytes)
            .param("keyId", attempt.verifier.keyId)
            .param("seconds", lifetime.toSeconds())
            .query(OffsetDateTime::class.java).single().toInstant()
    }

    /** 동시에 같은 값이 오면 뒤의 것은 앞의 커밋을 기다렸다가 조건에 맞지 않아 0행이 된다. */
    override fun useAttempt(stateHash: String, userId: UUID, sessionId: UUID): UsedYouTubeAttempt? = jdbc
        .sql(
            """
            UPDATE youtube_oauth_attempts SET consumed_at = clock_timestamp()
            WHERE state_hash = :stateHash AND user_id = :userId AND session_id = :sessionId
              AND consumed_at IS NULL AND expires_at > clock_timestamp()
            RETURNING id, channel_id, verifier_ciphertext, key_id
            """,
        )
        .param("stateHash", stateHash)
        .param("userId", userId)
        .param("sessionId", sessionId)
        .query { rs, _ -> UsedYouTubeAttempt(rs.uuid("id"), rs.uuid("channel_id"), rs.secret("verifier_ciphertext")) }
        .optional().getOrNull()

    override fun find(channelId: UUID): YouTubeConnection? = find(channelId, lock = "")

    override fun lock(channelId: UUID): YouTubeConnection? = find(channelId, lock = "FOR UPDATE")

    private fun find(channelId: UUID, lock: String): YouTubeConnection? = jdbc
        .sql(
            """
            SELECT connection_id, status, external_channel_id, external_channel_title, last_confirmed_channel_id,
                   authorized_at, confirmed_at, remote_revocation
            FROM channel_connections WHERE channel_id = :channelId AND provider = 'YOUTUBE' $lock
            """,
        )
        .param("channelId", channelId)
        .query { rs, _ ->
            YouTubeConnection(
                connectionId = rs.uuid("connection_id"),
                status = YouTubeConnectionStatus.valueOf(rs.getString("status")),
                channel = YouTubeChannel(rs.getString("external_channel_id"), rs.getString("external_channel_title")),
                lastConfirmedChannelId = rs.getString("last_confirmed_channel_id"),
                authorizedAt = rs.instant("authorized_at"),
                confirmedAt = rs.instantOrNull("confirmed_at"),
                remoteRevocation = rs.getString("remote_revocation")?.let(RemoteRevocation::valueOf),
            )
        }
        .optional().getOrNull()

    override fun findRefreshToken(connectionId: UUID): SealedSecret? = jdbc
        .sql(
            """
            SELECT refresh_token_ciphertext, key_id FROM channel_connections
            WHERE connection_id = :connectionId AND refresh_token_ciphertext IS NOT NULL
            """,
        )
        .param("connectionId", connectionId)
        .query { rs, _ -> rs.secret("refresh_token_ciphertext") }
        .optional().getOrNull()

    override fun saveAuthorized(connection: NewYouTubeConnection): Boolean = try {
        jdbc.sql(
            """
            INSERT INTO channel_connections (channel_id, provider, connection_id, status, external_channel_id,
                external_channel_title, scopes, refresh_token_ciphertext, key_id, authorized_by, authorized_at, updated_at)
            VALUES (:channelId, 'YOUTUBE', :connectionId, 'PENDING', :youtubeChannelId, :title, :scopes, :token, :keyId,
                :authorizedBy, clock_timestamp(), clock_timestamp())
            ON CONFLICT (channel_id, provider) DO UPDATE
            SET connection_id = EXCLUDED.connection_id, status = EXCLUDED.status,
                external_channel_id = EXCLUDED.external_channel_id, external_channel_title = EXCLUDED.external_channel_title,
                scopes = EXCLUDED.scopes, refresh_token_ciphertext = EXCLUDED.refresh_token_ciphertext, key_id = EXCLUDED.key_id,
                authorized_by = EXCLUDED.authorized_by, authorized_at = EXCLUDED.authorized_at, updated_at = EXCLUDED.updated_at,
                confirmed_by = NULL, confirmed_at = NULL, remote_revocation = NULL
            WHERE channel_connections.status <> 'CONNECTED'
            """,
        )
            .param("channelId", connection.channelId)
            .param("connectionId", connection.connectionId)
            .param("youtubeChannelId", connection.youtubeChannel.id)
            .param("title", connection.youtubeChannel.title)
            .param("scopes", connection.scopes.sorted().joinToString(" "))
            .param("token", connection.refreshToken.bytes)
            .param("keyId", connection.refreshToken.keyId)
            .param("authorizedBy", connection.authorizedBy)
            .update() == 1
    } catch (_: DuplicateKeyException) {
        throw YouTubeChannelInUseException()
    }

    override fun confirm(channelId: UUID, connectionId: UUID, youtubeChannelId: String, userId: UUID): Boolean = jdbc
        .sql(
            """
            UPDATE channel_connections
            SET status = 'CONNECTED', last_confirmed_channel_id = external_channel_id, confirmed_by = :userId,
                confirmed_at = clock_timestamp(), updated_at = clock_timestamp()
            WHERE channel_id = :channelId AND connection_id = :connectionId AND external_channel_id = :youtubeChannelId
              AND status = 'PENDING'
            """,
        )
        .param("channelId", channelId)
        .param("connectionId", connectionId)
        .param("youtubeChannelId", youtubeChannelId)
        .param("userId", userId)
        .update() == 1

    override fun replaceRefreshToken(connectionId: UUID, read: SealedSecret, next: SealedSecret): Boolean = change(
        "refresh_token_ciphertext = :next, key_id = :nextKeyId", "status = 'CONNECTED' AND refresh_token_ciphertext = :read",
        connectionId, "next" to next.bytes, "nextKeyId" to next.keyId, "read" to read.bytes,
    )

    override fun requireReconnect(connectionId: UUID, read: SealedSecret): Boolean = change(
        "status = 'RECONNECT_REQUIRED', refresh_token_ciphertext = NULL, key_id = NULL",
        "status = 'CONNECTED' AND refresh_token_ciphertext = :read", connectionId, "read" to read.bytes,
    )

    override fun disconnect(connectionId: UUID) {
        change(
            "status = 'DISCONNECTED', refresh_token_ciphertext = NULL, key_id = NULL, remote_revocation = 'UNCONFIRMED'",
            "status <> 'DISCONNECTED'", connectionId,
        )
    }

    override fun confirmRevocation(connectionId: UUID): Boolean =
        change("remote_revocation = 'CONFIRMED'", "remote_revocation = 'UNCONFIRMED'", connectionId)

    /** [assignments] 와 [condition] 은 이 클래스의 고정된 글만 받는다. 바꿨으면 true. */
    private fun change(assignments: String, condition: String, connectionId: UUID, vararg values: Pair<String, Any>): Boolean = jdbc
        .sql(
            """
            UPDATE channel_connections SET $assignments, updated_at = clock_timestamp()
            WHERE connection_id = :connectionId AND $condition
            """,
        )
        .param("connectionId", connectionId)
        .params(values.toMap())
        .update() == 1

    private fun ResultSet.secret(column: String) = SealedSecret(getString("key_id"), getBytes(column))
}
