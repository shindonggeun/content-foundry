package foundry.domainlayer.connection.application.service

import foundry.domainlayer.connection.application.port.out.GoogleAuth
import foundry.domainlayer.connection.application.port.out.GoogleRefresh
import foundry.domainlayer.connection.application.port.out.TokenCipher
import foundry.domainlayer.connection.application.port.out.YouTubeConnectionStore
import foundry.domainlayer.connection.domain.model.ConnectionException
import foundry.domainlayer.connection.domain.model.SealedSecret
import foundry.domainlayer.connection.domain.model.YouTubeConnection
import foundry.domainlayer.connection.domain.model.YouTubeConnectionStatus
import foundry.global.audit.AuditStore
import foundry.global.transaction.requireNoTransaction
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionOperations
import java.time.Instant
import java.util.UUID

enum class YouTubeRefusal(val message: String) {
    NOT_CONNECTED("YouTube 채널이 연결되어 있지 않습니다"),
    NOT_CONFIRMED("승인한 YouTube 채널이 맞는지 아직 확인하지 않았습니다"),
    RECONNECT_REQUIRED("YouTube 채널을 다시 연결해야 합니다"),

    /** 연결은 그대로다. 나중에 다시 부른다. */
    TEMPORARY("YouTube 토큰을 지금 갱신할 수 없습니다"),

    /** 연결은 그대로다. 서버의 설정을 고치기 전에는 다시 불러도 같다. */
    UNAVAILABLE("서버의 YouTube 설정으로 토큰을 갱신할 수 없습니다"),
}

class YouTubeAccessRefusedException(val refusal: YouTubeRefusal) : ConnectionException(refusal.message)

/** 요청에 쓸 토큰과, 그 토큰으로 올릴 채널. 비밀값이 있어 data class 로 두지 않는다. */
class YouTubeGrant(val connectionId: UUID, val youtubeChannelId: String, val accessToken: String, val expiresAt: Instant)

/**
 * YouTube 의 access token 을 내주는 유일한 입구. 사람이 확인한 연결에만 주고, 받은 값은 저장하지 않는다.
 *
 * 부를 때마다 갱신한다. 동시에 갱신해도 잠그지 않고, 읽은 토큰이 그대로일 때만 바꾸거나 지운다.
 * 늦게 온 결과가 새 연결이나 다른 호출이 저장한 토큰을 지우지 못한다.
 */
@Service
@Profile("api")
class YouTubeAccess(
    private val connections: YouTubeConnectionStore,
    private val google: GoogleAuth,
    private val cipher: TokenCipher,
    private val audit: AuditStore,
    private val transactions: TransactionOperations,
) {
    /**
     * DB 트랜잭션 안에서 부르면 안 된다.
     * @throws YouTubeAccessRefusedException 이 채널에는 지금 줄 수 없다
     */
    fun accessToken(channelId: UUID, traceId: String): YouTubeGrant {
        requireNoTransaction()
        val connection = connected(channelId)
        val connectionId = connection.connectionId
        val stored = connections.findRefreshToken(connectionId) ?: refuse(YouTubeRefusal.NOT_CONNECTED)
        val context = refreshTokenContext(channelId, connectionId)
        val refreshToken = cipher.open(stored, context) ?: refuse(YouTubeRefusal.UNAVAILABLE)
        val refreshed = when (val result = google.refresh(refreshToken)) {
            is GoogleRefresh.Refreshed -> result
            GoogleRefresh.Ended -> end(channelId, connectionId, stored, traceId)
            GoogleRefresh.Rejected -> refuse(YouTubeRefusal.UNAVAILABLE)
            GoogleRefresh.Deferred -> refuse(YouTubeRefusal.TEMPORARY)
        }
        val next = refreshed.refreshToken ?: refreshToken.takeUnless { cipher.isCurrent(stored) }
        if (next != null) connections.replaceRefreshToken(connectionId, stored, cipher.seal(next, context))
        // 갱신하는 동안 해제했거나 다른 채널로 바꿨으면 이 토큰을 쓰지 않는다
        if (connected(channelId).connectionId != connectionId) refuse(YouTubeRefusal.NOT_CONNECTED)
        return YouTubeGrant(connectionId, connection.channel.id, refreshed.accessToken, refreshed.expiresAt)
    }

    private fun connected(channelId: UUID): YouTubeConnection {
        val connection = connections.find(channelId) ?: refuse(YouTubeRefusal.NOT_CONNECTED)
        return when (connection.status) {
            YouTubeConnectionStatus.CONNECTED -> connection
            YouTubeConnectionStatus.PENDING -> refuse(YouTubeRefusal.NOT_CONFIRMED)
            YouTubeConnectionStatus.RECONNECT_REQUIRED -> refuse(YouTubeRefusal.RECONNECT_REQUIRED)
            YouTubeConnectionStatus.DISCONNECTED -> refuse(YouTubeRefusal.NOT_CONNECTED)
        }
    }

    private fun end(channelId: UUID, connectionId: UUID, stored: SealedSecret, traceId: String): Nothing {
        transactions.executeWithoutResult {
            if (connections.requireReconnect(connectionId, stored)) {
                audit.record(youTubeEvent(actorId = null, channelId, "YOUTUBE_RECONNECT_REQUIRED", connectionId, traceId))
            }
        }
        connected(channelId)
        // 그 사이 다른 호출이 새 토큰을 저장했거나 다시 연결했다. 다음에 부르면 그것을 쓴다
        refuse(YouTubeRefusal.TEMPORARY)
    }

    private fun refuse(refusal: YouTubeRefusal): Nothing = throw YouTubeAccessRefusedException(refusal)
}
