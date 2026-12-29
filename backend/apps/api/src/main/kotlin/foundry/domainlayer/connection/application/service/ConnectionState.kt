package foundry.domainlayer.connection.application.service

import foundry.domainlayer.connection.application.port.out.REFRESH_LIMIT
import foundry.domainlayer.connection.application.port.out.TokenFile
import foundry.domainlayer.connection.domain.model.ConnectionStatus
import foundry.domainlayer.connection.domain.model.ProviderConnection
import foundry.domainlayer.connection.domain.model.RemoteRevocation
import java.time.Instant
import java.util.UUID

/** DB 와 토큰 파일을 대조한 지금 상태. 연결한 적이 없으면 시각이 모두 null 이다. */
data class ConnectionState(
    val status: ConnectionStatus,
    val connectedAt: Instant? = null,
    val lastRefreshedAt: Instant? = null,
    val scheduledUseConsentedAt: Instant? = null,
    val remoteRevocation: RemoteRevocation? = null,
)

/** 잠그지 않고 읽기만 한다. 어긋난 DB 상태는 토큰을 쓰는 쪽이 고친다. */
internal fun connectionState(connection: ProviderConnection?, file: TokenFile, now: Instant): ConnectionState {
    if (connection == null) return ConnectionState(ConnectionStatus.DISCONNECTED)
    val unusable = connection.status == ConnectionStatus.CONNECTED && !file.holdsTokens(connection.connectionId, now)
    return ConnectionState(
        status = if (unusable) ConnectionStatus.RELOGIN_REQUIRED else connection.status,
        connectedAt = connection.connectedAt,
        lastRefreshedAt = connection.lastRefreshedAt,
        scheduledUseConsentedAt = connection.scheduledUseConsentedAt.takeUnless { unusable },
        remoteRevocation = connection.remoteRevocation,
    )
}

/** 막 시작한 갱신은 곧 끝나므로 연결된 것으로 본다. */
private fun TokenFile.holdsTokens(connectionId: UUID, now: Instant): Boolean {
    val tokens = read()?.tokens
    if (tokens == null || tokens.connectionId != connectionId) return false
    return tokens.refreshStartedAt == null || now <= tokens.refreshStartedAt.plus(REFRESH_LIMIT)
}
