package foundry.domainlayer.connection.domain.model

import java.time.Instant
import java.util.UUID

/** 화면이나 로그에 그대로 보여도 되는 문장만 담는다. 원인 예외는 토큰이나 주소가 섞일 수 있어 붙이지 않는다. */
open class ConnectionException(message: String) : RuntimeException(message)

/** 새 연결로 바꾸면 안 되는 까닭. */
enum class ConnectionBlock { CONNECTED, FOREIGN_TOKENS }

class ConnectionBlockedException(val block: ConnectionBlock, message: String) : ConnectionException(message)

/** 로그인 한 번이 연결로 이어지지 않았다. 메시지는 명령의 안내라 앱의 응답에는 쓰지 않는다. */
class SignInFailedException(
    message: String,
    /** 로그인 화면에서 사용자가 거부했다. */
    val denied: Boolean = false,
    /** 로그인하는 동안 다른 연결이 생겨 저장하지 않았다. */
    val block: ConnectionBlock? = null,
    /** 토큰이 발급됐을 수 있는데 해지하지 못했다. */
    val remoteUnconfirmed: Boolean = false,
) : ConnectionException(message)

enum class ConnectionStatus { CONNECTED, RELOGIN_REQUIRED, DISCONNECTED }

/** 해제할 때 인증 서버가 토큰을 폐기했는지. */
enum class RemoteRevocation { CONFIRMED, UNCONFIRMED }

/** DB 에 저장한 연결. [ownerActive] 는 연결한 사용자가 지금도 활성 관리자인지다. */
class ProviderConnection(
    val connectionId: UUID,
    val status: ConnectionStatus,
    val connectedBy: UUID,
    val ownerActive: Boolean,
    val connectedAt: Instant,
    val lastRefreshedAt: Instant?,
    val scheduledUseConsentedAt: Instant?,
    val remoteRevocation: RemoteRevocation?,
) {
    /** 사람이 없는 예약 작업을 돌려도 되는지. 거절 이유가 필요하면 `ChatGptAccess` 를 쓴다. */
    val allowsScheduledUse get() = status == ConnectionStatus.CONNECTED && ownerActive && scheduledUseConsentedAt != null
}
