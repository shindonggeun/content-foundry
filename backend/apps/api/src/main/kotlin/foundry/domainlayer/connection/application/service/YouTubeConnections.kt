package foundry.domainlayer.connection.application.service

import foundry.domainlayer.auth.application.service.RecentMfa
import foundry.domainlayer.auth.domain.model.Actor
import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.channel.domain.model.ChannelAction
import foundry.domainlayer.connection.application.port.out.GoogleAuth
import foundry.domainlayer.connection.application.port.out.TokenCipher
import foundry.domainlayer.connection.application.port.out.YouTubeConnectionStore
import foundry.domainlayer.connection.domain.model.SealedSecret
import foundry.domainlayer.connection.domain.model.YouTubeConnection
import foundry.domainlayer.connection.domain.model.YouTubeConnectionStatus
import foundry.global.audit.AuditStore
import foundry.global.error.UnprocessableRequestException
import foundry.global.error.VersionConflictException
import foundry.global.transaction.requireNoTransaction
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionOperations
import java.util.UUID

/** [available] 은 서버에 연결 설정이 있는지다. 연결한 적이 없으면 [connection] 이 null. */
class YouTubeConnectionView(val available: Boolean, val connection: YouTubeConnection?)

/** 콘텐츠 채널의 YouTube 연결을 보고, 맞는 채널인지 확인하고, 해제한다. */
@Service
@Profile("api")
class YouTubeConnections(
    private val connections: YouTubeConnectionStore,
    private val google: GoogleAuth,
    private val cipher: TokenCipher,
    private val access: ChannelAccess,
    private val recentMfa: RecentMfa,
    private val audit: AuditStore,
    private val transactions: TransactionOperations,
) {
    fun view(actor: Actor, channelId: UUID): YouTubeConnectionView {
        access.require(actor, channelId, ChannelAction.VIEW)
        return current(channelId)
    }

    /** 사람이 본 승인과 채널이 지금 것과 같을 때만 연결한다. 같은 값을 다시 보내면 같은 결과를 준다. */
    @Transactional
    fun confirm(
        session: Session, channelId: UUID, connectionId: UUID, youtubeChannelId: String, traceId: String,
    ): YouTubeConnectionView {
        access.require(session.actor, channelId, ChannelAction.MANAGE_CONNECTION)
        recentMfa.require(session.sessionId)
        connections.requireActive(channelId)
        val seen = connections.lock(channelId)?.takeIf { it.connectionId == connectionId && it.channel.id == youtubeChannelId }
        access.require(session.actor, channelId, ChannelAction.MANAGE_CONNECTION)
        if (seen?.status == YouTubeConnectionStatus.CONNECTED) return current(channelId)
        val token = seen?.let { connections.findRefreshToken(connectionId) } ?: throw VersionConflictException()
        // 열 수 없는 토큰을 연결된 것으로 보여 주면 업로드할 때에야 안다
        if (cipher.open(token, refreshTokenContext(channelId, connectionId)) == null) {
            throw UnprocessableRequestException(mapOf("youtube" to "서버의 키로 저장한 토큰을 열 수 없습니다"))
        }
        check(connections.confirm(channelId, connectionId, youtubeChannelId, session.actor.userId))
        val details = mapOf("youtubeChannelId" to youtubeChannelId)
        audit.record(youTubeEvent(session.actor.userId, channelId, "YOUTUBE_CONFIRMED", connectionId, traceId, details))
        return current(channelId)
    }

    /**
     * 토큰을 먼저 지우고 커밋한 뒤 Google 에 취소를 요청한다. 거꾸로면 취소한 뒤 멈췄을 때 끊긴 토큰이 연결된 채 남는다.
     * 설정이 꺼져 있거나 채널을 보관했어도 할 수 있다. 토큰을 열 수 없으면 요청하지 않고 확인하지 못한 것으로 둔다.
     */
    fun disconnect(session: Session, channelId: UUID, traceId: String): YouTubeConnectionView {
        requireNoTransaction()
        access.require(session.actor, channelId, ChannelAction.MANAGE_CONNECTION)
        recentMfa.require(session.sessionId)
        val ended = transactions.execute { clear(session, channelId, traceId) } ?: return current(channelId)
        val token = ended.token?.let { cipher.open(it, refreshTokenContext(channelId, ended.connectionId)) }
        if (token != null && google.revoke(token)) {
            transactions.executeWithoutResult {
                if (connections.confirmRevocation(ended.connectionId)) {
                    audit.record(
                        youTubeEvent(session.actor.userId, channelId, "YOUTUBE_REVOCATION_CONFIRMED", ended.connectionId, traceId),
                    )
                }
            }
        }
        return current(channelId)
    }

    private class Ended(val connectionId: UUID, val token: SealedSecret?)

    /** 이미 해제했거나 연결한 적이 없으면 null. */
    private fun clear(session: Session, channelId: UUID, traceId: String): Ended? {
        val connection = connections.lock(channelId)
        access.require(session.actor, channelId, ChannelAction.MANAGE_CONNECTION)
        if (connection == null || connection.status == YouTubeConnectionStatus.DISCONNECTED) return null
        val connectionId = connection.connectionId
        val token = connections.findRefreshToken(connectionId)
        connections.disconnect(connectionId)
        val details = mapOf("youtubeChannelId" to connection.channel.id)
        audit.record(youTubeEvent(session.actor.userId, channelId, "YOUTUBE_DISCONNECTED", connectionId, traceId, details))
        return Ended(connectionId, token)
    }

    private fun current(channelId: UUID) = YouTubeConnectionView(google.enabled, connections.find(channelId))
}
