package foundry.domainlayer.connection.application.service

import foundry.domainlayer.connection.application.port.out.AuthServer
import foundry.domainlayer.connection.application.port.out.ConnectionStore
import foundry.domainlayer.connection.application.port.out.LOCK_WAIT
import foundry.domainlayer.connection.application.port.out.RefreshResult
import foundry.domainlayer.connection.application.port.out.TokenFile
import foundry.domainlayer.connection.domain.model.ConnectionException
import foundry.domainlayer.connection.domain.model.ConnectionStatus
import foundry.domainlayer.connection.domain.model.StoredTokens
import foundry.domainlayer.connection.domain.model.UsePurpose
import foundry.global.transaction.requireNoTransaction
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.time.Clock
import java.time.Duration
import java.util.UUID

enum class AccessRefusal(val message: String) {
    NOT_CONNECTED("ChatGPT 에 연결되어 있지 않습니다"),
    RELOGIN_REQUIRED("ChatGPT 에 다시 로그인해야 합니다"),
    NOT_OWNER("ChatGPT 를 연결한 사용자의 요청이 아닙니다"),
    OWNER_INACTIVE("ChatGPT 를 연결한 사용자가 활성 관리자가 아닙니다"),
    CONSENT_REQUIRED("예약 작업에 ChatGPT 구독을 쓰는 동의가 꺼져 있습니다"),

    /** 일시적인 실패는 1분간 기다린다. 다른 JVM이 먼저 갱신했으면 다음 요청에서 새 세대를 읽는다. */
    TRY_LATER("ChatGPT 토큰을 지금 갱신할 수 없습니다"),
}

class AccessRefusedException(val refusal: AccessRefusal) : ConnectionException(refusal.message)

/**
 * access token 을 내주는 유일한 입구. 받은 값은 저장하지 않고 요청 하나에만 쓴다.
 *
 * 호출마다 파일의 연결과 발급 세대를 확인하므로 해제가 바로 적용된다. 갱신은 파일 잠금 안에서 하나만 보낸다.
 */
@Service
class ChatGptAccess(
    private val connections: ConnectionStore,
    private val file: TokenFile,
    private val auth: AuthServer,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /**
     * 만료가 가까우면 먼저 갱신한다. DB 트랜잭션 안에서 부르면 안 된다.
     * @throws AccessRefusedException 이 요청에는 줄 수 없다
     */
    fun accessToken(requestedBy: UUID, purpose: UsePurpose): String {
        requireNoTransaction()
        val connectionId = allowedConnection(requestedBy, purpose)
        val seen = readFile().tokens
        if (seen?.connectionId == connectionId) usable(seen)?.let { return it }
        // DB 에는 잠금을 푼 뒤 적는다. 그사이 해제되거나 새로 연결되면 조건이 맞지 않아 아무것도 바꾸지 않는다
        return when (val outcome = file.locked(LOCK_WAIT) { renew(connectionId, seen?.issued?.grant?.generation) }) {
            is Outcome.Usable -> {
                if (outcome.refreshed) record { connections.markRefreshed(connectionId) }
                // 기다리는 동안 해제되거나 동의가 꺼졌을 수 있다
                if (allowedConnection(requestedBy, purpose) != connectionId) throw AccessRefusedException(AccessRefusal.NOT_CONNECTED)
                outcome.access
            }
            Outcome.Broken -> {
                record { connections.requireRelogin(connectionId) }
                throw AccessRefusedException(AccessRefusal.RELOGIN_REQUIRED)
            }
        }
    }

    private fun allowedConnection(requestedBy: UUID, purpose: UsePurpose): UUID {
        val connection = connections.find()
        val refusal = when {
            connection == null || connection.status == ConnectionStatus.DISCONNECTED -> AccessRefusal.NOT_CONNECTED
            connection.connectedBy != requestedBy -> AccessRefusal.NOT_OWNER
            !connection.ownerActive -> AccessRefusal.OWNER_INACTIVE
            connection.status == ConnectionStatus.RELOGIN_REQUIRED -> AccessRefusal.RELOGIN_REQUIRED
            purpose == UsePurpose.SCHEDULED_JOB && connection.scheduledUseConsentedAt == null -> AccessRefusal.CONSENT_REQUIRED
            else -> return connection.connectionId
        }
        throw AccessRefusedException(refusal)
    }

    /** 파일이 없거나 읽을 수 없으면 폴더를 잘못 지정했거나 볼륨이 빠진 것일 수 있어 DB 를 바꾸지 않고 거절한다. */
    private fun readFile() = file.read() ?: throw AccessRefusedException(AccessRefusal.NOT_CONNECTED)

    /** 잠금 안에서 다시 읽은 발급 세대가 바뀌었으면 같은 요청에서 연달아 갱신하지 않는다. */
    private fun renew(connectionId: UUID, seenGeneration: UUID?): Outcome {
        val saved = readFile()
        // 전에 토큰을 지우고 DB 갱신에 실패했으면 여기서 DB 를 맞춘다
        val tokens = saved.tokens ?: return Outcome.Broken
        if (tokens.connectionId != connectionId) throw AccessRefusedException(AccessRefusal.NOT_CONNECTED)
        if (tokens.refreshStartedAt != null) return broken("refresh_interrupted")
        usable(tokens)?.let { return Outcome.Usable(it, refreshed = false) }
        if (tokens.issued.grant.generation != seenGeneration) throw AccessRefusedException(AccessRefusal.TRY_LATER)
        if (tokens.retryAt != null && clock.instant() < tokens.retryAt) return untilExpiry(tokens)

        file.write(saved.with(StoredTokens(connectionId, tokens.issued, refreshStartedAt = clock.instant())))
        // 여기서 예외가 나면 표시를 남긴다. 다음 호출이 다시 보내지 않고 재로그인으로 끝낸다
        return when (val result = auth.refresh(checkNotNull(saved.clientId), tokens.issued.refresh)) {
            is RefreshResult.Refreshed -> {
                // 저장이 끝난 토큰만 내준다. 저장하지 못한 refresh token 은 되찾을 수 없다
                file.write(saved.with(StoredTokens(connectionId, result.tokens)))
                Outcome.Usable(checkNotNull(result.tokens.access), refreshed = true)
            }
            is RefreshResult.Unusable -> broken(result.reason)
            is RefreshResult.Deferred -> {
                log.warn("ChatGPT 토큰 갱신을 미룹니다({})", result.reason)
                val waiting = StoredTokens(connectionId, tokens.issued, retryAt = clock.instant().plus(RETRY_DELAY))
                file.write(saved.with(waiting))
                untilExpiry(waiting)
            }
        }
    }

    private fun broken(reason: String): Outcome {
        log.warn("ChatGPT 에 다시 로그인해야 합니다({})", reason)
        try {
            file.clearTokens()
        } catch (e: ConnectionException) {
            // 갱신 표시가 남아 있어 이 토큰으로 다시 보내지 않는다. DB 상태는 그대로 바꾼다
            log.warn("쓸 수 없는 토큰을 지우지 못했습니다: {}", e.message)
        }
        return Outcome.Broken
    }

    private fun untilExpiry(tokens: StoredTokens): Outcome {
        val access = tokens.issued.access
        if (access == null || clock.instant() >= tokens.issued.expiresAt) throw AccessRefusedException(AccessRefusal.TRY_LATER)
        return Outcome.Usable(access, refreshed = false)
    }

    private fun usable(tokens: StoredTokens): String? = tokens.issued.access?.takeIf {
        val now = clock.instant()
        tokens.refreshStartedAt == null && now < tokens.issued.expiresAt && now <= tokens.issued.refreshAt
    }

    /** 토큰 파일이 원본이다. DB 에 적지 못해도 결과를 바꾸지 않는다. */
    private fun record(update: () -> Unit) = try {
        update()
    } catch (e: RuntimeException) {
        log.warn("ChatGPT 연결 상태를 DB 에 적지 못했습니다({})", e.javaClass.simpleName)
    }

    private sealed interface Outcome {
        class Usable(val access: String, val refreshed: Boolean) : Outcome
        data object Broken : Outcome
    }

    companion object {
        /** 갱신하지 못한 뒤 다시 해 보기까지의 시간. */
        val RETRY_DELAY: Duration = Duration.ofMinutes(1)
    }
}
