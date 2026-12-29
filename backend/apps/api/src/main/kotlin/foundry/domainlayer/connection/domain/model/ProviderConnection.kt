package foundry.domainlayer.connection.domain.model

import java.time.Instant
import java.util.UUID

/** 화면이나 로그에 그대로 보여도 되는 문장만 담는다. 원인 예외는 토큰이나 주소가 섞일 수 있어 붙이지 않는다. */
open class ConnectionException(message: String) : RuntimeException(message)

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
