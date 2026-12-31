package foundry.domainlayer.connection.application.service

import foundry.domainlayer.auth.application.service.RecentMfa
import foundry.domainlayer.auth.domain.model.Session
import foundry.domainlayer.channel.application.service.ChannelAccess
import foundry.domainlayer.channel.domain.model.ChannelAction
import foundry.domainlayer.connection.application.port.out.ExchangeResult
import foundry.domainlayer.connection.application.port.out.GoogleAuth
import foundry.domainlayer.connection.application.port.out.NewYouTubeAttempt
import foundry.domainlayer.connection.application.port.out.NewYouTubeConnection
import foundry.domainlayer.connection.application.port.out.TokenCipher
import foundry.domainlayer.connection.application.port.out.UsedYouTubeAttempt
import foundry.domainlayer.connection.application.port.out.YouTubeConnectionStore
import foundry.domainlayer.connection.domain.model.ConnectionException
import foundry.domainlayer.connection.domain.model.YOUTUBE_SCOPES
import foundry.domainlayer.connection.domain.model.YouTubeChannelInUseException
import foundry.domainlayer.connection.domain.model.YouTubeConnectionStatus
import foundry.domainlayer.connection.domain.model.YouTubeSignInResult
import foundry.global.audit.AuditEvent
import foundry.global.audit.AuditStore
import foundry.global.error.UnprocessableRequestException
import foundry.global.error.kinds
import foundry.global.hash.sha256Hex
import foundry.global.transaction.requireNoTransaction
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionOperations
import java.net.URI
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** [authorizeUri] 에는 일회용 `state` 가 들어 있다. 문자열로 새지 않게 data class 로 두지 않는다. */
class StartedYouTubeSignIn(val authorizeUri: URI, val expiresAt: Instant)

/** 브라우저가 Google 에서 돌아올 때 붙어 온 값. */
class YouTubeCallback(val state: String?, val code: String?, val error: String?)

/** 돌아갈 화면. 시작한 승인을 찾지 못하면 어느 채널인지 몰라 [channelId] 가 null 이다. */
class YouTubeLanding(val channelId: UUID?, val result: YouTubeSignInResult)

/** 콘텐츠 채널에 YouTube 채널을 잇는 승인의 시작과 마치기. 받은 채널은 사람이 확인하기 전까지 쓰지 못한다(ADR-102). */
@Service
@Profile("api")
class YouTubeConnecting(
    private val connections: YouTubeConnectionStore,
    private val google: GoogleAuth,
    private val cipher: TokenCipher,
    private val access: ChannelAccess,
    private val recentMfa: RecentMfa,
    private val audit: AuditStore,
    private val transactions: TransactionOperations,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** 같은 사용자가 이 채널에서 앞서 시작한 승인은 쓸 수 없게 된다. */
    @Transactional
    fun start(session: Session, channelId: UUID): StartedYouTubeSignIn {
        access.require(session.actor, channelId, ChannelAction.MANAGE_CONNECTION)
        recentMfa.require(session.sessionId)
        if (!google.enabled) throw UnprocessableRequestException(mapOf("youtube" to "서버에 YouTube 연결 설정이 없습니다"))
        requireOpen(session, channelId)
        // 연결한 채로 바꾸면 앞 채널의 승인을 어떻게 할지 정할 수 없다. 해제가 먼저다
        if (connections.find(channelId)?.status == YouTubeConnectionStatus.CONNECTED) {
            throw UnprocessableRequestException(mapOf("connection" to "이미 연결되어 있습니다. 먼저 해제하세요"))
        }
        val signIn = google.begin()
        val id = UUID.randomUUID()
        val attempt = NewYouTubeAttempt(
            id, stateHash(signIn.state), channelId, session.actor.userId, session.sessionId,
            cipher.seal(signIn.verifier, verifierContext(id)),
        )
        return StartedYouTubeSignIn(signIn.authorizeUri, connections.startAttempt(attempt, LIFETIME))
    }

    /** 승인을 먼저 끝내고 토큰을 한 번만 요청한다. 실패해도 예외를 던지지 않고 화면이 안내할 결과를 준다. */
    fun finish(session: Session, callback: YouTubeCallback, traceId: String): YouTubeLanding {
        requireNoTransaction()
        val attempt = callback.state?.let { connections.useAttempt(stateHash(it), session.actor.userId, session.sessionId) }
            ?: return YouTubeLanding(null, YouTubeSignInResult.FAILED)
        val result = orFailed { exchange(session, attempt, callback, traceId) }
        return YouTubeLanding(attempt.channelId, result)
    }

    private fun exchange(
        session: Session, attempt: UsedYouTubeAttempt, callback: YouTubeCallback, traceId: String,
    ): YouTubeSignInResult {
        when (callback.error) {
            null -> Unit
            "access_denied" -> return YouTubeSignInResult.DENIED
            // 주소에 적힌 글이라 로그에도 옮기지 않는다
            else -> fail("Google 이 오류로 돌려보냈습니다.")
        }
        requireOpen(session, attempt.channelId)
        val verifier = cipher.open(attempt.verifier, verifierContext(attempt.id)) ?: fail("승인을 시작할 때 쓴 키가 서버에 없습니다.")
        val code = callback.code?.takeIf { it.isNotEmpty() } ?: fail("돌아온 주소에 code 가 없습니다.")
        val result = when (val issued = google.exchange(code, verifier)) {
            ExchangeResult.Refused -> fail("토큰을 받지 못했습니다.")
            ExchangeResult.Lost -> YouTubeSignInResult.UNKNOWN
            is ExchangeResult.Issued -> orFailed { save(session, attempt.channelId, issued, traceId) }
        }
        if (result != YouTubeSignInResult.PENDING) recordUnused(session, attempt, result, traceId)
        return result
    }

    private fun save(session: Session, channelId: UUID, issued: ExchangeResult.Issued, traceId: String): YouTubeSignInResult {
        if (!issued.scopes.containsAll(YOUTUBE_SCOPES)) return YouTubeSignInResult.SCOPE
        val refreshToken = issued.refreshToken ?: return YouTubeSignInResult.NO_REFRESH_TOKEN
        val channels = google.myChannels(issued.accessToken) ?: fail("승인한 계정의 채널을 읽지 못했습니다.")
        if (channels.isEmpty()) return YouTubeSignInResult.NO_CHANNEL
        val channel = channels.singleOrNull() ?: return YouTubeSignInResult.MANY_CHANNELS

        val connectionId = UUID.randomUUID()
        val connection = NewYouTubeConnection(
            connectionId, channelId, session.actor.userId, channel, issued.scopes,
            cipher.seal(refreshToken, refreshTokenContext(channelId, connectionId)),
        )
        return try {
            transactions.execute {
                requireOpen(session, channelId)
                if (!connections.saveAuthorized(connection)) return@execute YouTubeSignInResult.ALREADY_CONNECTED
                val details = mapOf("youtubeChannelId" to channel.id)
                audit.record(youTubeEvent(session.actor.userId, channelId, "YOUTUBE_AUTHORIZED", connectionId, traceId, details))
                YouTubeSignInResult.PENDING
            }
        } catch (_: YouTubeChannelInUseException) {
            YouTubeSignInResult.CHANNEL_IN_USE
        }
    }

    /**
     * 토큰은 버렸지만 Google 에는 승인이 남았을 수 있다. 여기서 취소하지 않는다.
     * 취소는 이 앱에 준 승인 전체를 지울 수 있어, 같은 계정으로 이미 연결한 다른 콘텐츠 채널까지 끊는다.
     */
    private fun recordUnused(session: Session, attempt: UsedYouTubeAttempt, result: YouTubeSignInResult, traceId: String) {
        val details = mapOf("result" to result.code, "remoteGrant" to "MAY_REMAIN")
        audit.record(
            AuditEvent(
                session.actor.userId, attempt.channelId, "YOUTUBE_AUTHORIZATION_UNUSED", "YOUTUBE_OAUTH_ATTEMPT",
                attempt.id, traceId, details,
            ),
        )
    }

    /** 보관한 채널이거나 그 사이 역할이 바뀌었으면 거절한다. 트랜잭션 안이면 커밋까지 보관을 막는다. */
    private fun requireOpen(session: Session, channelId: UUID) {
        connections.requireActive(channelId)
        access.require(session.actor, channelId, ChannelAction.MANAGE_CONNECTION)
    }

    private fun fail(reason: String): Nothing = throw ConnectionException(reason)

    /** 브라우저가 옮겨 온 화면이라 오류 본문 대신 안내할 결과를 돌려준다. 이유는 로그에만 남긴다. */
    private fun orFailed(step: () -> YouTubeSignInResult): YouTubeSignInResult = try {
        step()
    } catch (e: Exception) {
        log.warn("YouTube 연결을 마치지 못했습니다: {}", (e as? ConnectionException)?.message ?: e.kinds())
        YouTubeSignInResult.FAILED
    }

    private companion object {
        val LIFETIME: Duration = Duration.ofMinutes(10)

        fun stateHash(state: String) = sha256Hex(state.toByteArray())

        fun verifierContext(attemptId: UUID) = "youtube|verifier|$attemptId"
    }
}

/** 암호문이 어느 연결의 것인지 묶는 값. */
internal fun refreshTokenContext(channelId: UUID, connectionId: UUID) = "youtube|refresh|$channelId|$connectionId"

/** 토큰, `state`, 채널의 이름은 넣지 않는다. */
internal fun youTubeEvent(
    actorId: UUID?, channelId: UUID, action: String, connectionId: UUID, traceId: String, details: Map<String, String> = emptyMap(),
) = AuditEvent(actorId, channelId, action, "CHANNEL_CONNECTION", connectionId, traceId, details)
